package main

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"mime"
	"net"
	"net/http"
	"net/http/httputil"
	"net/netip"
	"net/url"
	"os"
	"os/signal"
	"path/filepath"
	"strconv"
	"strings"
	"syscall"
	"time"
	"unicode/utf8"

	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"
)

type server struct {
	db           *pgxpool.Pool
	compat       http.Handler
	secureCookie bool
	accelMedia   bool
	mediaDir     string
	downloadsDir string
	trusted      []netip.Prefix
	apk          apkCache
}

type apiProblem struct {
	status  int
	message string
}

func (p apiProblem) Error() string             { return p.message }
func problem(status int, message string) error { return apiProblem{status, message} }

func writeJSON(w http.ResponseWriter, status int, value any) {
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(value)
}

func handle(endpoint func(http.ResponseWriter, *http.Request) error) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		err := endpoint(w, r)
		if err == nil {
			return
		}
		w.Header().Del("Set-Cookie")
		var p apiProblem
		if errors.As(err, &p) {
			writeJSON(w, p.status, map[string]string{"error": p.message})
			return
		}
		if errors.Is(err, pgx.ErrNoRows) {
			writeJSON(w, http.StatusNotFound, map[string]string{"error": "记录不存在或已撤回。"})
			return
		}
		// Driver errors can include parameters such as names, credentials or photo data.
		log.Printf("request %s %s failed (%T)", r.Method, r.Pattern, err)
		writeJSON(w, http.StatusInternalServerError, map[string]string{"error": "服务器处理失败，请稍后再试。"})
	}
}

func readJSON(w http.ResponseWriter, r *http.Request, maxBytes int64, dst any) error {
	contentType, _, _ := mime.ParseMediaType(r.Header.Get("Content-Type"))
	if contentType != "application/json" {
		return problem(http.StatusUnsupportedMediaType, "请使用 JSON 格式提交。")
	}
	if r.ContentLength == 0 || r.ContentLength > maxBytes {
		return problem(http.StatusRequestEntityTooLarge, "请求为空或超过大小限制。")
	}
	raw, err := io.ReadAll(http.MaxBytesReader(w, r.Body, maxBytes))
	var tooLarge *http.MaxBytesError
	if errors.As(err, &tooLarge) {
		return problem(http.StatusRequestEntityTooLarge, "请求为空或超过大小限制。")
	}
	if err != nil {
		return problem(http.StatusBadRequest, "请求内容无法解析。")
	}
	if len(raw) == 0 {
		return problem(http.StatusRequestEntityTooLarge, "请求为空或超过大小限制。")
	}
	if !utf8.Valid(raw) {
		return problem(http.StatusBadRequest, "请求内容无法解析。")
	}
	if raw = bytes.TrimSpace(raw); len(raw) == 0 || raw[0] != '{' {
		return problem(http.StatusBadRequest, "请求格式无效。")
	}
	if !json.Valid(raw) {
		return problem(http.StatusBadRequest, "请求内容无法解析。")
	}
	decoder := json.NewDecoder(bytes.NewReader(raw))
	decoder.UseNumber()
	if decoder.Decode(dst) != nil {
		return problem(http.StatusBadRequest, "请求内容无法解析。")
	}
	return nil
}

func pathID(r *http.Request) (int64, error) {
	id, err := strconv.ParseInt(r.PathValue("id"), 10, 64)
	if err != nil || strings.HasPrefix(r.PathValue("id"), "+") || len(r.PathValue("id")) > 18 || id <= 0 {
		return 0, problem(http.StatusNotFound, "记录不存在或已撤回。")
	}
	return id, nil
}

func writeTx(ctx context.Context, db *pgxpool.Pool) (pgx.Tx, error) {
	tx, err := db.Begin(ctx)
	if err != nil {
		return nil, err
	}
	if _, err := tx.Exec(ctx, "SELECT pg_advisory_xact_lock(1610613545)"); err != nil {
		_ = tx.Rollback(context.Background())
		return nil, err
	}
	return tx, nil
}

func audit(ctx context.Context, tx pgx.Tx, actor int64, kind string, target int64, before, after any, reason string) error {
	prev, err := json.Marshal(before)
	if err != nil {
		return err
	}
	next, err := json.Marshal(after)
	if err != nil {
		return err
	}
	_, err = tx.Exec(ctx, "INSERT INTO audit(actor,kind,target,before_state,after_state,reason,created_at) VALUES($1,$2,$3,$4,$5,$6,$7)",
		actor, kind, target, string(prev), string(next), reason, isoUTC(time.Now()))
	return err
}

const epochSeconds = "floor(extract(epoch FROM clock_timestamp()))::bigint"

func isoUTC(t time.Time) string { return t.UTC().Format("2006-01-02T15:04:05+00:00") }

func envOr(name, fallback string) string {
	if value := strings.TrimSpace(os.Getenv(name)); value != "" {
		return value
	}
	return fallback
}

func trustedProxies() []netip.Prefix {
	addresses := strings.Split(os.Getenv("CAMPUS_TRUSTED_PROXIES"), ",")
	if os.Getenv("CAMPUS_TRUST_LOCAL_PROXY") == "1" {
		addresses = append(addresses, "127.0.0.1/32", "::1/128")
	}
	var prefixes []netip.Prefix
	for _, value := range addresses {
		if prefix, err := netip.ParsePrefix(strings.TrimSpace(value)); err == nil {
			prefixes = append(prefixes, prefix)
		} else if address, err := netip.ParseAddr(strings.TrimSpace(value)); err == nil {
			prefixes = append(prefixes, netip.PrefixFrom(address, address.BitLen()))
		}
	}
	return prefixes
}

func (s *server) clientIP(r *http.Request) string {
	peer, _, err := net.SplitHostPort(r.RemoteAddr)
	if err != nil {
		peer = r.RemoteAddr
	}
	address, err := netip.ParseAddr(peer)
	if err != nil {
		if peer == "" {
			return "unknown"
		}
		return peer
	}
	isTrusted := func(address netip.Addr) bool {
		for _, prefix := range s.trusted {
			if prefix.Contains(address) {
				return true
			}
		}
		return false
	}
	if isTrusted(address) {
		if real, err := netip.ParseAddr(strings.TrimSpace(r.Header.Get("X-Real-IP"))); err == nil && real.Zone() == "" {
			return real.String()
		}
		list := strings.Split(r.Header.Get("X-Forwarded-For"), ",")
		for i := len(list) - 1; i >= 0; i-- {
			if candidate, err := netip.ParseAddr(strings.TrimSpace(list[i])); err == nil && candidate.Zone() == "" {
				address = candidate
				if !isTrusted(candidate) {
					break
				}
			}
		}
	}
	return address.String()
}

func unavailable(w http.ResponseWriter, _ *http.Request) {
	w.Header().Set("Cache-Control", "no-store")
	w.Header().Set("X-Content-Type-Options", "nosniff")
	w.Header().Set("Referrer-Policy", "strict-origin-when-cross-origin")
	writeJSON(w, http.StatusServiceUnavailable, map[string]string{"error": "此功能暂不可用，请稍后再试。"})
}

func makeCompat(rawURL string, clientIP func(*http.Request) string) (http.Handler, error) {
	if rawURL == "" {
		return http.HandlerFunc(unavailable), nil
	}
	upstream, err := url.Parse(rawURL)
	if err != nil || upstream.Scheme != "http" || upstream.Port() == "" || upstream.User != nil ||
		(upstream.Path != "" && upstream.Path != "/") || upstream.RawQuery != "" || upstream.Fragment != "" {
		return nil, errors.New("CAMPUS_COMPAT_URL must be a loopback HTTP origin")
	}
	addr, err := netip.ParseAddr(upstream.Hostname())
	if err != nil || !addr.IsLoopback() {
		return nil, errors.New("CAMPUS_COMPAT_URL must use a loopback IP")
	}
	transport := http.DefaultTransport.(*http.Transport).Clone()
	transport.Proxy = nil
	proxy := &httputil.ReverseProxy{
		Transport: transport,
		Rewrite: func(p *httputil.ProxyRequest) {
			p.SetURL(upstream)
			p.Out.Host = p.In.Host
			p.Out.Header.Set("X-Real-IP", clientIP(p.In))
			p.Out.Header.Set("X-Forwarded-For", clientIP(p.In))
		},
		ErrorHandler: func(w http.ResponseWriter, r *http.Request, _ error) { unavailable(w, r) },
	}
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Del("Cache-Control")
		w.Header().Del("X-Content-Type-Options")
		w.Header().Del("Referrer-Policy")
		proxy.ServeHTTP(w, r)
	}), nil
}

func (s *server) routes() http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("GET /healthz", handle(func(w http.ResponseWriter, r *http.Request) error {
		if err := s.db.Ping(r.Context()); err != nil {
			unavailable(w, r)
			return nil
		}
		writeJSON(w, http.StatusOK, map[string]bool{"ok": true})
		return nil
	}))
	mux.HandleFunc("GET /api/session", handle(s.session))
	for _, mode := range []string{"login", "register", "recover"} {
		mux.HandleFunc("POST /api/"+mode, handle(func(w http.ResponseWriter, r *http.Request) error {
			return s.authenticate(w, r, mode)
		}))
	}
	mux.HandleFunc("POST /api/logout", handle(s.logout))
	mux.HandleFunc("POST /api/account/delete", handle(s.deleteAccount))
	mux.HandleFunc("POST /api/community/{id}/vote", handle(s.vote))
	mux.HandleFunc("POST /api/community/{id}/name", handle(s.name))
	mux.HandleFunc("GET /api/community", handle(s.community))
	mux.HandleFunc("GET /api/community/page/{page}", handle(s.community))
	mux.HandleFunc("GET /api/home", handle(s.home))
	mux.HandleFunc("GET /api/journal", handle(s.journal))
	mux.HandleFunc("GET /api/cats/{id}", handle(s.cat))
	mux.HandleFunc("POST /api/cats/{id}/favorite", handle(s.favorite))
	mux.HandleFunc("GET /api/map/config", handle(s.mapConfig))
	mux.HandleFunc("GET /api/map/sightings", handle(s.mapSightings))
	mux.HandleFunc("GET /api/areas", handle(s.areas))
	mux.HandleFunc("GET /api/app/version", handle(s.appVersion))
	mux.HandleFunc("GET /api/me", handle(s.me))
	mux.HandleFunc("GET /api/me/album", handle(s.album))
	mux.HandleFunc("GET /api/me/frames/{id}", handle(s.encounter))
	mux.HandleFunc("GET /api/surveys", handle(s.surveys))
	mux.HandleFunc("POST /api/surveys/start", handle(s.surveyStart))
	for _, action := range []string{"finish", "withdraw"} {
		mux.HandleFunc("POST /api/surveys/{id}/"+action, handle(func(w http.ResponseWriter, r *http.Request) error {
			return s.surveyUpdate(w, r, action)
		}))
	}
	mux.HandleFunc("GET /media/{kind}/{file}", handle(s.media))
	mux.HandleFunc("POST /api/identify", handle(s.identify))
	mux.HandleFunc("POST /api/detect", handle(s.detect))
	mux.HandleFunc("POST /api/sightings", handle(s.upload))
	mux.HandleFunc("GET /api/review", handle(s.reviewQueue))
	mux.HandleFunc("POST /api/review/{id}", handle(s.mutate(reviewIdentity, true, true)))
	mux.HandleFunc("POST /api/cats/{id}/breed", handle(s.mutate(reviewBreed, true, true)))
	mux.HandleFunc("POST /api/cats/{id}/profile", handle(s.mutate(updateProfile, true, true)))
	mux.HandleFunc("POST /api/cats/{id}/merge", handle(s.mutate(mergeCats, true, true)))
	mux.HandleFunc("POST /api/areas", handle(s.mutate(manageAreas, true, false)))
	mux.HandleFunc("POST /api/cats/{id}/aliases", handle(s.mutate(addAlias, false, true)))
	mux.HandleFunc("POST /api/aliases/{id}/review", handle(s.mutate(reviewAlias, true, true)))
	mux.HandleFunc("POST /api/sightings/{id}/suggest", handle(s.mutate(suggestCat, false, true)))

	// Staged rollout forwards a fixed list of unported v0.6.8 operations to the local compatibility API.
	for _, path := range []string{
		"GET /api/agent/settings", "POST /api/agent/settings", "GET /api/agent/status", "POST /api/agent/chat",
		"GET /api/review/{id}/similar",
	} {
		mux.Handle(path, s.compat)
	}
	mux.HandleFunc("/", func(w http.ResponseWriter, r *http.Request) {
		if !strings.HasPrefix(r.URL.Path, "/api/") && !strings.HasPrefix(r.URL.Path, "/media/") &&
			r.URL.Path != "/internal" && !strings.HasPrefix(r.URL.Path, "/internal/") &&
			(r.Method == http.MethodGet || r.Method == http.MethodHead) {
			s.compat.ServeHTTP(w, r)
			return
		}
		status, message := http.StatusNotFound, "接口不存在。"
		if r.Method != http.MethodGet && r.Method != http.MethodPost && r.Method != http.MethodHead {
			status, message = http.StatusMethodNotAllowed, "不支持该请求方式。"
		}
		writeJSON(w, status, map[string]string{"error": message})
	})

	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Cache-Control", "no-store")
		w.Header().Set("X-Content-Type-Options", "nosniff")
		w.Header().Set("Referrer-Policy", "strict-origin-when-cross-origin")
		if strings.HasPrefix(r.URL.Path, "/api/") && r.Method != http.MethodGet && r.Method != http.MethodPost {
			writeJSON(w, http.StatusMethodNotAllowed, map[string]string{"error": "不支持该请求方式。"})
			return
		}
		if r.Method == http.MethodPost {
			if origin := r.Header.Get("Origin"); origin != "" {
				parsed, err := url.Parse(origin)
				if err != nil || parsed.Host != r.Host || (parsed.Scheme != "http" && parsed.Scheme != "https") {
					writeJSON(w, http.StatusForbidden, map[string]string{"error": "请求来源无效。"})
					return
				}
			}
		}
		mux.ServeHTTP(w, r)
	})
}

func run() error {
	config, err := pgxpool.ParseConfig(os.Getenv("CAMPUS_DATABASE_URL"))
	if err != nil || os.Getenv("CAMPUS_DATABASE_URL") == "" {
		return errors.New("valid CAMPUS_DATABASE_URL required")
	}
	if config.MaxConns > 16 {
		config.MaxConns = 16
	}
	ctx, cancel := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer cancel()
	pool, err := pgxpool.NewWithConfig(ctx, config)
	if err != nil {
		return errors.New("PostgreSQL pool setup failed")
	}
	defer pool.Close()
	pingCtx, stopPing := context.WithTimeout(ctx, 10*time.Second)
	err = pool.Ping(pingCtx)
	stopPing()
	if err != nil {
		return errors.New("PostgreSQL connection failed")
	}
	data := envOr("CAMPUS_DATA_DIR", "../instance")
	s := &server{
		db:           pool,
		secureCookie: os.Getenv("CAMPUS_SECURE_COOKIE") == "1",
		accelMedia:   os.Getenv("CAMPUS_ACCEL_MEDIA") == "1",
		mediaDir:     envOr("CAMPUS_MEDIA_DIR", filepath.Join(data, "media")),
		downloadsDir: envOr("CAMPUS_DOWNLOADS_DIR", "downloads"),
		trusted:      trustedProxies(),
	}
	s.compat, err = makeCompat(os.Getenv("CAMPUS_COMPAT_URL"), s.clientIP)
	if err != nil {
		return err
	}
	if len(os.Args) > 1 {
		if len(os.Args) != 2 || os.Args[1] != "settle" {
			return errors.New("usage: campuscats [settle]")
		}
		if err := s.closeDue(ctx); err != nil {
			return fmt.Errorf("poll settlement failed (%T)", err)
		}
		return s.pruneExpiredAuth(ctx)
	}
	service := &http.Server{
		Addr:    envOr("CAMPUS_GO_BIND", "127.0.0.1:8766"),
		Handler: s.routes(), ReadHeaderTimeout: 5 * time.Second,
		ReadTimeout: 45 * time.Second, IdleTimeout: 30 * time.Second, WriteTimeout: 100 * time.Second,
	}
	shutdown := make(chan struct{})
	go func() {
		defer close(shutdown)
		<-ctx.Done()
		stopCtx, stop := context.WithTimeout(context.Background(), 95*time.Second)
		defer stop()
		_ = service.Shutdown(stopCtx)
	}()
	log.Printf("CampusCats Go listening on %s", service.Addr)
	if err := service.ListenAndServe(); err != nil && !errors.Is(err, http.ErrServerClosed) {
		return err
	}
	<-shutdown
	return nil
}

func main() {
	if err := run(); err != nil {
		log.Fatal(err)
	}
}
