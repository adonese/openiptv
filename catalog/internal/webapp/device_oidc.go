package webapp

import (
	"context"
	"crypto/sha256"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"strings"
	"time"
)

const deviceGrantType = "urn:ietf:params:oauth:grant-type:device_code"

type deviceAuthorization struct {
	DeviceCode           string `json:"device_code"`
	UserCode             string `json:"user_code"`
	VerificationURI      string `json:"verification_uri"`
	VerificationComplete string `json:"verification_uri_complete"`
	ExpiresIn            int64  `json:"expires_in"`
	Interval             int64  `json:"interval"`
	nonce, verifier      string
}

// Error text never contains the upstream response, tokens or device codes.
type deviceEndpointError struct {
	status int
	code   string
}

func (e *deviceEndpointError) Error() string {
	return fmt.Sprintf("OIDC endpoint returned %d", e.status)
}

func (o *OIDCClient) startDevice(ctx context.Context) (deviceAuthorization, error) {
	var auth deviceAuthorization
	nonce, err := randomToken(24)
	if err != nil {
		return auth, err
	}
	verifier, err := randomToken(48)
	if err != nil {
		return auth, err
	}
	challenge := sha256.Sum256([]byte(verifier))
	form := url.Values{
		"client_id": {o.config.OIDCClientID}, "client_secret": {o.config.OIDCClientSecret},
		"scope": {"openid profile email offline_access"}, "nonce": {nonce},
		"code_challenge_method": {"S256"}, "code_challenge": {base64.RawURLEncoding.EncodeToString(challenge[:])},
	}
	request, err := http.NewRequestWithContext(ctx, http.MethodPost,
		o.config.OIDCIssuer+"/protocol/openid-connect/auth/device", strings.NewReader(form.Encode()))
	if err != nil {
		return auth, errors.New("invalid device endpoint")
	}
	request.Header.Set("Content-Type", "application/x-www-form-urlencoded")
	request.Header.Set("Accept", "application/json")
	response, err := o.http.Do(request)
	if err != nil {
		return auth, errors.New("device endpoint unavailable")
	}
	defer response.Body.Close()
	if response.StatusCode != http.StatusOK {
		return auth, &deviceEndpointError{status: response.StatusCode}
	}
	if err := json.NewDecoder(io.LimitReader(response.Body, 64<<10)).Decode(&auth); err != nil {
		return deviceAuthorization{}, errors.New("invalid device authorization response")
	}
	if auth.DeviceCode == "" || len(auth.DeviceCode) > 8192 || auth.UserCode == "" || len(auth.UserCode) > 128 ||
		auth.ExpiresIn < 1 || auth.ExpiresIn > 1800 || auth.Interval < 0 || auth.Interval > 60 ||
		!validDeviceVerification(auth.VerificationURI, o.config.OIDCIssuer) {
		return deviceAuthorization{}, errors.New("invalid device authorization response")
	}
	if auth.VerificationComplete == "" {
		verification, _ := url.Parse(auth.VerificationURI)
		q := verification.Query()
		q.Set("user_code", auth.UserCode)
		verification.RawQuery = q.Encode()
		auth.VerificationComplete = verification.String()
	}
	complete, err := url.Parse(auth.VerificationComplete)
	if err != nil || !validDeviceVerification(auth.VerificationComplete, o.config.OIDCIssuer) ||
		len(complete.Query()["user_code"]) != 1 || complete.Query().Get("user_code") != auth.UserCode {
		return deviceAuthorization{}, errors.New("invalid device verification URL")
	}
	if auth.Interval == 0 {
		auth.Interval = 5
	}
	auth.nonce, auth.verifier = nonce, verifier
	return auth, nil
}

func validDeviceVerification(raw, issuer string) bool {
	u, err := url.Parse(raw)
	origin, originErr := url.Parse(issuer)
	return err == nil && originErr == nil && len(raw) <= 2048 && u.User == nil && u.Fragment == "" &&
		u.Scheme == origin.Scheme && u.Host == origin.Host && u.Path == origin.Path+"/device" &&
		u.RawPath == "" && (u.Scheme == "https" || loopbackURL(u))
}

func (o *OIDCClient) pollDevice(ctx context.Context, auth deviceAuthorization) (Session, error) {
	tokens, err := o.exchange(ctx, url.Values{
		"grant_type": {deviceGrantType}, "device_code": {auth.DeviceCode}, "code_verifier": {auth.verifier},
	})
	if err != nil {
		return Session{}, err
	}
	claims, err := o.verifier.Verify(ctx, tokens.IDToken, auth.nonce)
	if err != nil {
		return Session{}, &deviceEndpointError{status: http.StatusUnauthorized, code: "invalid_token"}
	}
	session, err := o.sessionFromTokens(tokens, claims)
	if err != nil {
		return Session{}, &deviceEndpointError{status: http.StatusUnauthorized, code: "invalid_token"}
	}
	return session, nil
}

func devicePollFailure(err error, interval time.Duration) (string, time.Duration) {
	var failure *deviceEndpointError
	if errors.As(err, &failure) {
		switch failure.code {
		case "authorization_pending":
			return "pending", interval
		case "slow_down":
			return "pending", min(interval+5*time.Second, 5*time.Minute)
		case "access_denied":
			return "denied", interval
		case "expired_token":
			return "expired", interval
		}
		if failure.status != 408 && failure.status != 429 && failure.status < 500 {
			return "failed", interval
		}
	}
	// RFC 8628 requires reduced frequency after connection failures.
	return "pending", min(interval*2, 5*time.Minute)
}
