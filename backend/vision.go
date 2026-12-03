package main

import (
	"bytes"
	"context"
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"errors"
	"io"
	"log"
	"net"
	"net/http"
	"net/url"
	"os"
	"strings"
	"time"
)

const photoRequestLimit = 9 * 1024 * 1024

var visionHTTP = &http.Client{
	Transport: &http.Transport{
		DialContext:  (&net.Dialer{Timeout: 3 * time.Second}).DialContext,
		MaxIdleConns: 4, IdleConnTimeout: 30 * time.Second,
	},
	Timeout: 60 * time.Second,
	CheckRedirect: func(_ *http.Request, _ []*http.Request) error {
		return http.ErrUseLastResponse
	},
}

type visionEndpoint struct {
	origin string
	key    string
}

type visionTraceKey struct{}

func newVisionID() string {
	var id [16]byte
	rand.Read(id[:])
	return hex.EncodeToString(id[:])
}

func traceVision(next func(http.ResponseWriter, *http.Request) error) func(http.ResponseWriter, *http.Request) error {
	return func(w http.ResponseWriter, r *http.Request) error {
		id := newVisionID()
		w.Header().Set("X-Request-ID", id)
		return next(w, r.WithContext(context.WithValue(r.Context(), visionTraceKey{}, id)))
	}
}

func visionConfig() visionEndpoint {
	origin, key := os.Getenv("CAMPUS_VISION_URL"), os.Getenv("CAMPUS_VISION_KEY")
	u, err := url.Parse(origin)
	if err != nil || u.Scheme != "http" || u.User != nil || u.Port() == "" || u.RawQuery != "" ||
		u.Fragment != "" || (u.Path != "" && u.Path != "/") || len(key) < 32 ||
		(u.Hostname() != "127.0.0.1" && u.Hostname() != "::1") {
		return visionEndpoint{}
	}
	return visionEndpoint{origin: strings.TrimRight(origin, "/"), key: key}
}

func (endpoint visionEndpoint) call(r *http.Request, action string, body any, result any) error {
	started := time.Now()
	id, _ := r.Context().Value(visionTraceKey{}).(string)
	if id == "" {
		id = newVisionID()
	}
	status := 0
	outcome := "unavailable"
	defer func() {
		log.Printf("vision request_id=%s action=%s status=%d outcome=%s elapsed_ms=%d",
			id, action, status, outcome, time.Since(started).Milliseconds())
	}()
	if endpoint.origin == "" {
		return problem(503, "视觉服务暂不可用，请稍后再试。")
	}
	payload, err := json.Marshal(body)
	if err != nil {
		return err
	}
	req, err := http.NewRequestWithContext(
		r.Context(), http.MethodPost, endpoint.origin+"/internal/v1/"+action, bytes.NewReader(payload),
	)
	if err != nil {
		return err
	}
	req.Header.Set("Authorization", "Bearer "+endpoint.key)
	req.Header.Set("Content-Type", "application/json")
	req.Header.Set("X-Request-ID", id)
	response, err := visionHTTP.Do(req)
	if err != nil {
		return problem(503, "视觉服务暂不可用，请稍后再试。")
	}
	defer response.Body.Close()
	status = response.StatusCode
	outcome = "invalid_response"
	const maxReply = 32 * 1024 * 1024
	encoded, err := io.ReadAll(io.LimitReader(response.Body, maxReply+1))
	if err != nil || len(encoded) > maxReply {
		return problem(502, "视觉服务返回无效，请稍后再试。")
	}
	if response.StatusCode != http.StatusOK {
		outcome = "rejected"
		var body struct{ Error string }
		if json.Unmarshal(encoded, &body) == nil && body.Error != "" &&
			(response.StatusCode == 400 || response.StatusCode == 404 ||
				response.StatusCode == 409 || response.StatusCode == 413 ||
				response.StatusCode == 422 || response.StatusCode == 503) {
			return problem(response.StatusCode, body.Error)
		}
		return problem(503, "视觉服务暂不可用，请稍后再试。")
	}
	if err := json.Unmarshal(encoded, result); err != nil {
		return errors.New("invalid internal vision response")
	}
	outcome = "ok"
	return nil
}

func internalResult(w http.ResponseWriter, r *http.Request, action string, body any) error {
	endpoint := visionConfig()
	var response json.RawMessage
	if err := endpoint.call(r, action, body, &response); err != nil {
		return err
	}
	writeJSON(w, http.StatusOK, response)
	return nil
}

func (s *server) identify(w http.ResponseWriter, r *http.Request) error {
	return s.imageOperation(w, r, "identify")
}

func (s *server) detect(w http.ResponseWriter, r *http.Request) error {
	return s.imageOperation(w, r, "detect")
}

func (s *server) imageOperation(w http.ResponseWriter, r *http.Request, action string) error {
	user, err := s.currentUser(r)
	if err != nil {
		return err
	}
	if err := s.limitPhoto(r, user, false); err != nil {
		return err
	}
	var body map[string]json.RawMessage
	if err := readJSON(w, r, photoRequestLimit, &body); err != nil {
		return err
	}
	if body == nil {
		return problem(400, "请求格式无效。")
	}
	delete(body, "_user_id")
	if user != nil {
		body["_user_id"], _ = json.Marshal(user.ID)
	}
	return internalResult(w, r, action, body)
}
