package main

import (
	"bytes"
	"context"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"image"
	"image/png"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
)

func TestNormalizeAvatar(t *testing.T) {
	var raw bytes.Buffer
	if err := png.Encode(&raw, image.NewRGBA(image.Rect(0, 0, 300, 600))); err != nil {
		t.Fatal(err)
	}
	encoded := base64.StdEncoding.EncodeToString(raw.Bytes())
	avatar, err := normalizeAvatar("data:image/png;base64," + encoded)
	if err != nil {
		t.Fatal(err)
	}
	info, format, err := image.DecodeConfig(bytes.NewReader(avatar))
	if err != nil || format != "jpeg" || info.Width != 256 || info.Height != 256 {
		t.Fatalf("unexpected normalized image: %+v, %q, %v", info, format, err)
	}
	if _, err := normalizeAvatar("data:image/jpeg;base64," + encoded); err == nil {
		t.Fatal("expected rejection of a mismatched image format")
	}
}

func TestGoAccountProfiles(t *testing.T) {
	db := isolatedDatabase(t)
	ctx := context.Background()
	t.Setenv("CAMPUS_REGISTRATION_CODE_KEY", "profile-test-only-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa")
	codes := map[string]string{}
	failedSend := false
	s := &server{db: db, sendRegistrationMail: func(_ context.Context, email, code string) error {
		if failedSend {
			return errors.New("simulated SMTP outage")
		}
		codes[email] = code
		return nil
	}}
	handler := s.routes()
	call := func(method, path string, value any, cookie *http.Cookie, status int) *httptest.ResponseRecorder {
		t.Helper()
		var body []byte
		if value != nil {
			body, _ = json.Marshal(value)
		}
		req := httptest.NewRequest(method, path, bytes.NewReader(body))
		if method == http.MethodPost {
			req.Header.Set("Content-Type", "application/json")
		}
		if cookie != nil {
			req.AddCookie(cookie)
		}
		w := httptest.NewRecorder()
		handler.ServeHTTP(w, req)
		if w.Code != status {
			t.Fatalf("%s %s: expected %d, got %d %s", method, path, status, w.Code, w.Body.String())
		}
		return w
	}
	expireCooldown := func(email string) {
		t.Helper()
		if _, err := db.Exec(ctx, "UPDATE registration_code_requests SET requested_at=0 WHERE email=$1", email); err != nil {
			t.Fatal(err)
		}
	}
	requestCode := func(email string, status int) {
		t.Helper()
		call("POST", "/api/register/code", map[string]string{"email": email}, nil, status)
	}
	register := func(email, code string, status int) *http.Cookie {
		t.Helper()
		w := call("POST", "/api/register", map[string]string{
			"email": email, "password": "password-archive", "nickname": "巡猫", "verification_code": code,
		}, nil, status)
		if status == 200 {
			return w.Result().Cookies()[0]
		}
		return nil
	}
	const email = "finder@example.test"
	register(email, "", 400)
	requestCode(email, 200)
	requestCode(email, 429)
	first := codes[email]
	if !registrationDigits.MatchString(first) {
		t.Fatalf("expected a six-digit code")
	}
	expireCooldown(email)
	failedSend = true
	requestCode(email, 503)
	failedSend = false
	var current string
	if err := db.QueryRow(ctx, "SELECT request_id FROM registration_codes WHERE email=$1", email).Scan(&current); err != nil {
		t.Fatal(err)
	}
	wrong := "000000"
	if wrong == first {
		wrong = "000001"
	}
	for range 5 {
		register(email, wrong, 400)
	}
	register(email, first, 400)
	requestCode(email, 200)
	owner := register(email, codes[email], 200)
	register(email, codes[email], 400)
	call("POST", "/api/register/code", map[string]string{"email": "viewer@example.test"}, nil, 200)
	viewer := register("viewer@example.test", codes["viewer@example.test"], 200)

	me := call("GET", "/api/me", nil, owner, 200).Body.String()
	if strings.Count(me, `"unlocked":false`) != 3 {
		t.Fatalf("starter badge catalog missing locked badges: %s", me)
	}
	call("POST", "/api/me/avatar", map[string]string{"preset": "avatar-17"}, owner, 200)
	profile := call("POST", "/api/me/profile", map[string]any{"share": true, "bio": "校园观察者"}, owner, 200)
	var changed struct {
		Profile userProfile `json:"profile"`
	}
	if err := json.Unmarshal(profile.Body.Bytes(), &changed); err != nil || changed.Profile.ShareToken == nil {
		t.Fatalf("missing share token: %v %s", err, profile.Body.String())
	}
	sharePath := fmt.Sprintf("/api/profiles/%s", *changed.Profile.ShareToken)
	call("GET", sharePath, nil, nil, 401)
	visible := call("GET", sharePath, nil, viewer, 200).Body.String()
	for _, secret := range []string{email, "share_token", "sightings", "community_notifications"} {
		if strings.Contains(visible, secret) {
			t.Fatalf("shared profile exposed %q: %s", secret, visible)
		}
	}
	if !strings.Contains(visible, "avatar-17") {
		t.Fatalf("preset missing in shared profile: %s", visible)
	}
	var raw bytes.Buffer
	if err := png.Encode(&raw, image.NewRGBA(image.Rect(0, 0, 256, 256))); err != nil {
		t.Fatal(err)
	}
	call("POST", "/api/me/avatar", map[string]string{
		"image": "data:image/png;base64," + base64.StdEncoding.EncodeToString(raw.Bytes()),
	}, owner, 200)
	call("GET", "/api/me/avatar", nil, viewer, 404)
	call("GET", sharePath+"/avatar", nil, nil, 401)
	avatar := call("GET", sharePath+"/avatar", nil, viewer, 200)
	if avatar.Header().Get("Cache-Control") != "private, no-store" {
		t.Fatal("shared avatar must not be cached")
	}
	call("POST", "/api/me/profile", map[string]any{"share": false}, owner, 200)
	call("GET", sharePath, nil, viewer, 404)
	call("GET", sharePath+"/avatar", nil, viewer, 404)
	call("POST", "/api/me/avatar", map[string]bool{"remove": true}, owner, 200)
	call("GET", "/api/me/avatar", nil, owner, 404)
}
