package main

import (
	"bytes"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"os"
	"path/filepath"
	"regexp"
	"strings"
	"time"
)

const (
	appReleaseApplicationID   = "dev.mohamed.openiptv.community"
	appReleaseSchemaVersion   = 1
	maximumAppReleaseManifest = 64 * 1024
)

var (
	errAppReleasesDisabled = errors.New("app releases are disabled")
	appReleaseVersionToken = regexp.MustCompile(`^[0-9A-Za-z][0-9A-Za-z._+-]{0,63}$`)
	appReleaseTag          = regexp.MustCompile(`^[0-9A-Za-z][0-9A-Za-z._+-]{0,127}$`)
	appReleaseCommit       = regexp.MustCompile(`^[0-9a-fA-F]{7,64}$`)
)

type AppReleaseManifest struct {
	SchemaVersion int                `json:"schemaVersion"`
	ApplicationID string             `json:"applicationId"`
	VersionName   string             `json:"versionName"`
	VersionCode   int64              `json:"versionCode"`
	Tag           string             `json:"tag"`
	Commit        string             `json:"commit"`
	PublishedAt   string             `json:"publishedAt"`
	APK           AppReleaseArtifact `json:"apk"`
}

type AppReleaseArtifact struct {
	File   string `json:"file"`
	SHA256 string `json:"sha256"`
	Size   int64  `json:"size"`
}

type loadedAppRelease struct {
	manifest         AppReleaseManifest
	manifestContents []byte
	manifestModTime  time.Time
	apkPath          string
	apkModTime       time.Time
}

func (s *Service) appReleaseLatest(w http.ResponseWriter, r *http.Request) {
	release, err := loadAppRelease(s.cfg.AppReleaseDirectory)
	if err != nil {
		writeAppReleaseLoadError(w, err)
		return
	}

	manifestHash := sha256.Sum256(release.manifestContents)
	w.Header().Set("Cache-Control", "public, max-age=300, must-revalidate")
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	w.Header().Set("ETag", `"sha256-`+hex.EncodeToString(manifestHash[:])+`"`)
	w.Header().Set("X-Content-Type-Options", "nosniff")
	http.ServeContent(
		w,
		r,
		"latest.json",
		release.manifestModTime,
		bytes.NewReader(release.manifestContents),
	)
}

func (s *Service) appReleaseAPK(w http.ResponseWriter, r *http.Request) {
	release, err := loadAppRelease(s.cfg.AppReleaseDirectory)
	if err != nil {
		writeAppReleaseLoadError(w, err)
		return
	}
	if r.PathValue("filename") != release.manifest.APK.File {
		w.Header().Set("Cache-Control", "no-store")
		writeErrorMessage(w, http.StatusNotFound, "app release not found")
		return
	}

	apk, err := os.Open(release.apkPath)
	if err != nil {
		w.Header().Set("Cache-Control", "no-store")
		writeErrorMessage(w, http.StatusServiceUnavailable, "app release is temporarily unavailable")
		return
	}
	defer apk.Close()

	w.Header().Set("Cache-Control", "public, max-age=31536000, immutable")
	w.Header().Set("Content-Disposition", fmt.Sprintf(`attachment; filename="%s"`, release.manifest.APK.File))
	w.Header().Set("Content-Type", "application/vnd.android.package-archive")
	w.Header().Set("ETag", `"sha256-`+strings.ToLower(release.manifest.APK.SHA256)+`"`)
	w.Header().Set("X-Checksum-SHA256", strings.ToLower(release.manifest.APK.SHA256))
	w.Header().Set("X-Content-Type-Options", "nosniff")
	http.ServeContent(w, r, release.manifest.APK.File, release.apkModTime, apk)
}

func writeAppReleaseLoadError(w http.ResponseWriter, err error) {
	w.Header().Set("Cache-Control", "no-store")
	w.Header().Set("X-Content-Type-Options", "nosniff")
	if errors.Is(err, errAppReleasesDisabled) {
		writeErrorMessage(w, http.StatusNotFound, "app releases are not configured")
		return
	}
	writeErrorMessage(w, http.StatusServiceUnavailable, "app release is temporarily unavailable")
}

func loadAppRelease(directory string) (loadedAppRelease, error) {
	directory = strings.TrimSpace(directory)
	if directory == "" {
		return loadedAppRelease{}, errAppReleasesDisabled
	}

	manifestPath := filepath.Join(directory, "latest.json")
	manifestInfo, err := os.Lstat(manifestPath)
	if err != nil {
		return loadedAppRelease{}, fmt.Errorf("inspect app release manifest: %w", err)
	}
	if !manifestInfo.Mode().IsRegular() {
		return loadedAppRelease{}, errors.New("app release manifest is not a regular file")
	}
	manifestFile, err := os.Open(manifestPath)
	if err != nil {
		return loadedAppRelease{}, fmt.Errorf("open app release manifest: %w", err)
	}
	manifestContents, readErr := io.ReadAll(io.LimitReader(manifestFile, maximumAppReleaseManifest+1))
	closeErr := manifestFile.Close()
	if readErr != nil {
		return loadedAppRelease{}, fmt.Errorf("read app release manifest: %w", readErr)
	}
	if closeErr != nil {
		return loadedAppRelease{}, fmt.Errorf("close app release manifest: %w", closeErr)
	}
	if len(manifestContents) == 0 || len(manifestContents) > maximumAppReleaseManifest {
		return loadedAppRelease{}, errors.New("app release manifest has an invalid size")
	}

	var manifest AppReleaseManifest
	decoder := json.NewDecoder(bytes.NewReader(manifestContents))
	decoder.DisallowUnknownFields()
	if err := decoder.Decode(&manifest); err != nil {
		return loadedAppRelease{}, fmt.Errorf("decode app release manifest: %w", err)
	}
	if err := requireJSONEOF(decoder); err != nil {
		return loadedAppRelease{}, fmt.Errorf("decode app release manifest: %w", err)
	}
	if err := validateAppReleaseManifest(manifest); err != nil {
		return loadedAppRelease{}, err
	}

	apkPath := filepath.Join(directory, manifest.APK.File)
	apkInfo, err := os.Lstat(apkPath)
	if err != nil {
		return loadedAppRelease{}, fmt.Errorf("inspect app release APK: %w", err)
	}
	if !apkInfo.Mode().IsRegular() {
		return loadedAppRelease{}, errors.New("app release APK is not a regular file")
	}
	if apkInfo.Size() != manifest.APK.Size {
		return loadedAppRelease{}, errors.New("app release APK size does not match its manifest")
	}

	return loadedAppRelease{
		manifest:         manifest,
		manifestContents: manifestContents,
		manifestModTime:  manifestInfo.ModTime(),
		apkPath:          apkPath,
		apkModTime:       apkInfo.ModTime(),
	}, nil
}

func requireJSONEOF(decoder *json.Decoder) error {
	var trailing any
	if err := decoder.Decode(&trailing); !errors.Is(err, io.EOF) {
		if err == nil {
			return errors.New("multiple JSON values are not allowed")
		}
		return err
	}
	return nil
}

func validateAppReleaseManifest(manifest AppReleaseManifest) error {
	if manifest.SchemaVersion != appReleaseSchemaVersion {
		return errors.New("unsupported app release manifest schema")
	}
	if manifest.ApplicationID != appReleaseApplicationID {
		return errors.New("app release manifest has an invalid application id")
	}
	if !appReleaseVersionToken.MatchString(manifest.VersionName) {
		return errors.New("app release manifest has an invalid version name")
	}
	if manifest.VersionCode < 1 || manifest.VersionCode > 2_100_000_000 {
		return errors.New("app release manifest has an invalid version code")
	}
	if !appReleaseTag.MatchString(manifest.Tag) {
		return errors.New("app release manifest has an invalid tag")
	}
	if !appReleaseCommit.MatchString(manifest.Commit) {
		return errors.New("app release manifest has an invalid commit")
	}
	publishedAt, err := time.Parse(time.RFC3339, manifest.PublishedAt)
	if err != nil || !strings.HasSuffix(manifest.PublishedAt, "Z") || publishedAt.Location() != time.UTC {
		return errors.New("app release manifest has an invalid publication time")
	}
	wantAPKFile := "OpenIPTV-" + manifest.VersionName + ".apk"
	if manifest.APK.File != wantAPKFile || filepath.Base(manifest.APK.File) != manifest.APK.File {
		return errors.New("app release manifest has an invalid APK filename")
	}
	if manifest.APK.Size < 1 {
		return errors.New("app release manifest has an invalid APK size")
	}
	digest, err := hex.DecodeString(manifest.APK.SHA256)
	if err != nil || len(digest) != sha256.Size {
		return errors.New("app release manifest has an invalid APK checksum")
	}
	return nil
}
