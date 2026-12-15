package main

import (
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"testing"
)

func TestAppReleaseRoutesArePublicAndServeOnlyTheCurrentVerifiedArtifact(t *testing.T) {
	directory := t.TempDir()
	apkContents := []byte("signed APK fixture")
	manifest, manifestContents := writeAppReleaseFixture(t, directory, "1.2.3", 123, apkContents)
	service := &Service{cfg: Config{
		AppReleaseDirectory: directory,
		ReadToken:           "catalog-read-token",
	}}
	handler := service.Routes()

	latest := httptest.NewRecorder()
	handler.ServeHTTP(latest, httptest.NewRequest(http.MethodGet, "/v1/app/releases/latest", nil))
	if latest.Code != http.StatusOK || latest.Body.String() != string(manifestContents) {
		t.Fatalf("latest response = %d %q", latest.Code, latest.Body.String())
	}
	if got := latest.Header().Get("Content-Type"); got != "application/json; charset=utf-8" {
		t.Fatalf("latest Content-Type = %q", got)
	}
	if got := latest.Header().Get("Cache-Control"); got != "public, max-age=300, must-revalidate" {
		t.Fatalf("latest Cache-Control = %q", got)
	}
	if got := latest.Header().Get("ETag"); !strings.HasPrefix(got, `"sha256-`) {
		t.Fatalf("latest ETag = %q", got)
	}

	apk := httptest.NewRecorder()
	handler.ServeHTTP(
		apk,
		httptest.NewRequest(http.MethodGet, "/v1/app/releases/"+manifest.APK.File, nil),
	)
	if apk.Code != http.StatusOK || apk.Body.String() != string(apkContents) {
		t.Fatalf("APK response = %d %q", apk.Code, apk.Body.String())
	}
	if got := apk.Header().Get("Content-Type"); got != "application/vnd.android.package-archive" {
		t.Fatalf("APK Content-Type = %q", got)
	}
	if got := apk.Header().Get("Content-Disposition"); got != `attachment; filename="`+manifest.APK.File+`"` {
		t.Fatalf("APK Content-Disposition = %q", got)
	}
	if got := apk.Header().Get("X-Checksum-SHA256"); got != manifest.APK.SHA256 {
		t.Fatalf("APK checksum header = %q", got)
	}

	rangeRequest := httptest.NewRequest(http.MethodGet, "/v1/app/releases/"+manifest.APK.File, nil)
	rangeRequest.Header.Set("Range", "bytes=0-5")
	rangeResponse := httptest.NewRecorder()
	handler.ServeHTTP(rangeResponse, rangeRequest)
	if rangeResponse.Code != http.StatusPartialContent || rangeResponse.Body.String() != string(apkContents[:6]) {
		t.Fatalf("range response = %d %q", rangeResponse.Code, rangeResponse.Body.String())
	}

	head := httptest.NewRecorder()
	handler.ServeHTTP(
		head,
		httptest.NewRequest(http.MethodHead, "/v1/app/releases/"+manifest.APK.File, nil),
	)
	if head.Code != http.StatusOK || head.Body.Len() != 0 ||
		head.Header().Get("Content-Length") != strconv.Itoa(len(apkContents)) {
		t.Fatalf("HEAD response = %d length=%q body=%q", head.Code, head.Header().Get("Content-Length"), head.Body.String())
	}

	oldRelease := httptest.NewRecorder()
	handler.ServeHTTP(
		oldRelease,
		httptest.NewRequest(http.MethodGet, "/v1/app/releases/OpenIPTV-1.2.2.apk", nil),
	)
	if oldRelease.Code != http.StatusNotFound {
		t.Fatalf("non-current APK status = %d, want 404", oldRelease.Code)
	}

	protected := httptest.NewRecorder()
	handler.ServeHTTP(protected, httptest.NewRequest(http.MethodGet, "/v1/status", nil))
	if protected.Code != http.StatusUnauthorized {
		t.Fatalf("catalog status = %d, want 401", protected.Code)
	}
}

func TestAppReleaseRoutesFailClosedWithoutAConsistentRelease(t *testing.T) {
	t.Run("disabled", func(t *testing.T) {
		handler := (&Service{}).Routes()
		response := httptest.NewRecorder()
		handler.ServeHTTP(response, httptest.NewRequest(http.MethodGet, "/v1/app/releases/latest", nil))
		if response.Code != http.StatusNotFound || response.Header().Get("Cache-Control") != "no-store" {
			t.Fatalf("disabled response = %d headers=%v", response.Code, response.Header())
		}
	})

	t.Run("missing manifest", func(t *testing.T) {
		handler := (&Service{cfg: Config{AppReleaseDirectory: t.TempDir()}}).Routes()
		response := httptest.NewRecorder()
		handler.ServeHTTP(response, httptest.NewRequest(http.MethodGet, "/v1/app/releases/latest", nil))
		if response.Code != http.StatusServiceUnavailable || response.Header().Get("Cache-Control") != "no-store" {
			t.Fatalf("missing response = %d headers=%v", response.Code, response.Header())
		}
	})

	t.Run("size mismatch", func(t *testing.T) {
		directory := t.TempDir()
		manifest, _ := writeAppReleaseFixture(t, directory, "2.0.0", 200, []byte("apk"))
		manifest.APK.Size++
		writeManifest(t, directory, manifest)
		handler := (&Service{cfg: Config{AppReleaseDirectory: directory}}).Routes()
		response := httptest.NewRecorder()
		handler.ServeHTTP(response, httptest.NewRequest(http.MethodGet, "/v1/app/releases/latest", nil))
		if response.Code != http.StatusServiceUnavailable || strings.Contains(response.Body.String(), directory) {
			t.Fatalf("mismatch response = %d %q", response.Code, response.Body.String())
		}
	})
}

func TestValidateAppReleaseManifestRejectsUnsafeMetadata(t *testing.T) {
	valid := validAppReleaseManifest("1.2.3", 123, []byte("apk"))
	tests := []struct {
		name   string
		mutate func(*AppReleaseManifest)
	}{
		{"schema", func(value *AppReleaseManifest) { value.SchemaVersion = 2 }},
		{"application id", func(value *AppReleaseManifest) { value.ApplicationID = "other.app" }},
		{"version name", func(value *AppReleaseManifest) { value.VersionName = "../escape" }},
		{"version code", func(value *AppReleaseManifest) { value.VersionCode = 0 }},
		{"tag", func(value *AppReleaseManifest) { value.Tag = "bad tag" }},
		{"commit", func(value *AppReleaseManifest) { value.Commit = "not-a-commit" }},
		{"published at", func(value *AppReleaseManifest) { value.PublishedAt = "2026-08-17T12:00:00+04:00" }},
		{"APK filename", func(value *AppReleaseManifest) { value.APK.File = "../release.apk" }},
		{"APK size", func(value *AppReleaseManifest) { value.APK.Size = 0 }},
		{"APK checksum", func(value *AppReleaseManifest) { value.APK.SHA256 = "abcd" }},
	}
	for _, test := range tests {
		t.Run(test.name, func(t *testing.T) {
			candidate := valid
			test.mutate(&candidate)
			if err := validateAppReleaseManifest(candidate); err == nil {
				t.Fatalf("invalid manifest passed: %#v", candidate)
			}
		})
	}
}

func writeAppReleaseFixture(
	t *testing.T,
	directory string,
	versionName string,
	versionCode int64,
	apkContents []byte,
) (AppReleaseManifest, []byte) {
	t.Helper()
	manifest := validAppReleaseManifest(versionName, versionCode, apkContents)
	if err := os.WriteFile(filepath.Join(directory, manifest.APK.File), apkContents, 0o644); err != nil {
		t.Fatal(err)
	}
	return manifest, writeManifest(t, directory, manifest)
}

func validAppReleaseManifest(versionName string, versionCode int64, apkContents []byte) AppReleaseManifest {
	digest := sha256.Sum256(apkContents)
	return AppReleaseManifest{
		SchemaVersion: appReleaseSchemaVersion,
		ApplicationID: appReleaseApplicationID,
		VersionName:   versionName,
		VersionCode:   versionCode,
		Tag:           "v" + versionName,
		Commit:        "0123456789abcdef0123456789abcdef01234567",
		PublishedAt:   "2026-08-17T12:00:00Z",
		APK: AppReleaseArtifact{
			File:   "OpenIPTV-" + versionName + ".apk",
			SHA256: hex.EncodeToString(digest[:]),
			Size:   int64(len(apkContents)),
		},
	}
}

func writeManifest(t *testing.T, directory string, manifest AppReleaseManifest) []byte {
	t.Helper()
	contents, err := json.MarshalIndent(manifest, "", "  ")
	if err != nil {
		t.Fatal(err)
	}
	contents = append(contents, '\n')
	if err := os.WriteFile(filepath.Join(directory, "latest.json"), contents, 0o644); err != nil {
		t.Fatal(err)
	}
	return contents
}
