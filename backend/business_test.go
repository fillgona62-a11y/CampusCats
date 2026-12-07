package main

import (
	"context"
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"os"
	"strings"
	"sync"
	"sync/atomic"
	"testing"

	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"
)

func isolatedDatabase(t *testing.T) *pgxpool.Pool {
	t.Helper()
	connection := os.Getenv("CAMPUS_GO_TEST_DATABASE_URL")
	if connection == "" {
		t.Skip("CAMPUS_GO_TEST_DATABASE_URL is not configured")
	}
	ctx := context.Background()
	admin, err := pgx.Connect(ctx, connection)
	if err != nil {
		t.Fatal(err)
	}
	token, err := tokenValue(12)
	if err != nil {
		t.Fatal(err)
	}
	schema := pgx.Identifier{"go_test_" + token}.Sanitize()
	if _, err := admin.Exec(ctx, "CREATE SCHEMA "+schema); err != nil {
		_ = admin.Close(ctx)
		t.Fatal(err)
	}
	t.Cleanup(func() {
		if _, err := admin.Exec(ctx, "DROP SCHEMA "+schema+" CASCADE"); err != nil {
			t.Error(err)
		}
		_ = admin.Close(ctx)
	})
	config, err := pgxpool.ParseConfig(connection)
	if err != nil {
		t.Fatal(err)
	}
	config.ConnConfig.RuntimeParams["search_path"] = schema
	config.MaxConns = 36
	pool, err := pgxpool.NewWithConfig(ctx, config)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(pool.Close)
	ddl, err := os.ReadFile("../server/schema_postgres.sql")
	if err != nil {
		t.Fatal(err)
	}
	if _, err := pool.Exec(ctx, string(ddl), pgx.QueryExecModeSimpleProtocol); err != nil {
		t.Fatal(err)
	}
	return pool
}

func TestGoBusinessCompatibility(t *testing.T) {
	db := isolatedDatabase(t)
	ctx := context.Background()
	t.Setenv("CAMPUS_REGISTRATION_CODE_KEY", "go-test-only-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaa")
	s := &server{db: db, mediaDir: t.TempDir()}
	mux := s.routes()

	call := func(method, path, body string, cookie *http.Cookie) *httptest.ResponseRecorder {
		req := httptest.NewRequest(method, path, strings.NewReader(body))
		if method == http.MethodPost {
			req.Header.Set("Content-Type", "application/json")
		}
		if cookie != nil {
			req.AddCookie(cookie)
		}
		w := httptest.NewRecorder()
		mux.ServeHTTP(w, req)
		return w
	}
	check := func(got *httptest.ResponseRecorder, code int) string {
		t.Helper()
		if got.Code != code {
			t.Fatalf("expected HTTP %d, got %d: %s", code, got.Code, got.Body.String())
		}
		return got.Body.String()
	}
	register := func(email string) (*http.Cookie, int64) {
		t.Helper()
		const code = "132946"
		id := profileID()
		if _, err := db.Exec(ctx, "INSERT INTO registration_codes(email,code_digest,expires_at,request_id) VALUES($1,$2,"+epochSeconds+"+600,$3)",
			email, registrationDigest(registrationKey(), email, id, code), id); err != nil {
			t.Fatal(err)
		}
		response := call("POST", "/api/register", fmt.Sprintf(`{"email":%q,"nickname":"卷卷","password":"校园密码1234","verification_code":%q}`, email, code), nil)
		body := check(response, 200)
		var result struct {
			User     user   `json:"user"`
			Recovery string `json:"recovery_code"`
		}
		if err := json.Unmarshal([]byte(body), &result); err != nil || result.Recovery == "" || len(response.Result().Cookies()) != 1 {
			t.Fatalf("invalid registration response %v, %s", err, body)
		}
		return response.Result().Cookies()[0], result.User.ID
	}
	owner, ownerID := register("owner@example.test")
	member, memberID := register("voter@example.test")
	check(call("POST", "/api/login", `{"email":"OWNER@example.test","password":"校园密码1234"}`, nil), 200)
	check(call("GET", "/api/session", "", owner), 200)
	check(call("GET", "/api/home", "", nil), 200)
	check(call("GET", "/api/journal", "", nil), 200)
	check(call("GET", "/api/map/sightings", "", nil), 200)
	check(call("GET", "/api/areas", "", nil), 200)
	check(call("GET", "/api/surveys", "", owner), 200)

	makeSighting := func(key string, catID *int64) int64 {
		t.Helper()
		frameMedia := strings.Repeat(key, 64) + ".jpg"
		if err := os.WriteFile(s.mediaDir+"/"+frameMedia, []byte("sample-media-"+key), 0600); err != nil {
			t.Fatal(err)
		}
		row := db.QueryRow(ctx, `INSERT INTO frames(user_id,request_id,request_hash,image,area,note,observed_at)
            VALUES($1,$2,'hash',$3,'琴园绿地','','2026-12-02T14:00:00+00:00') RETURNING id`, ownerID, key, frameMedia)
		var frameID int64
		if err := row.Scan(&frameID); err != nil {
			t.Fatal(err)
		}
		state := "pending"
		if catID != nil {
			state = "confirmed"
		}
		row = db.QueryRow(ctx, `INSERT INTO sightings(frame_id,box,crop,analysis,status,cat_id)
            VALUES($1,'[0,0,1,1]',$2,'{"usable":false,"warnings":[],"coat_hint":"橘白"}',$3,$4) RETURNING id`, frameID, frameMedia, state, catID)
		var sid int64
		if err := row.Scan(&sid); err != nil {
			t.Fatal(err)
		}
		return sid
	}
	var catID int64
	if err := db.QueryRow(ctx, "INSERT INTO cats(name,coat) VALUES('卷卷','橘白') RETURNING id").Scan(&catID); err != nil {
		t.Fatal(err)
	}
	anchor := makeSighting("a", &catID)
	pending := makeSighting("b", nil)
	topic := "/api/community/" + fmt.Sprint(pending)
	if _, err := db.Exec(ctx, `INSERT INTO community_topics(sighting_id,state,closes,options,distribution,calibrated)
        VALUES($1,'poll',`+epochSeconds+`+86400,$2,'{"new":0.5,"unclear":0.5}',0)`, pending, fmt.Sprintf(`["%d"]`, catID)); err != nil {
		t.Fatal(err)
	}
	check(call("GET", "/api/cats/"+fmt.Sprint(catID), "", owner), 200)
	check(call("POST", "/api/cats/"+fmt.Sprint(catID)+"/favorite", `{"saved":true}`, owner), 200)
	check(call("GET", "/api/me", "", owner), 200)
	check(call("GET", "/api/me/album", "", owner), 200)
	if _, err := db.Exec(ctx, "UPDATE frames SET location_json=$1 WHERE id=1",
		`{"latitude":41.7247,"longitude":123.4931,"crs":"GCJ02","source":"manual"}`); err != nil {
		t.Fatal(err)
	}
	for _, response := range []*httptest.ResponseRecorder{
		call("GET", "/api/me/frames/1", "", owner),
		call("GET", "/api/cats/"+fmt.Sprint(catID), "", nil),
	} {
		if body := check(response, 200); !strings.Contains(body, `"crs":"GCJ02"`) ||
			strings.Contains(body, `"location_json"`) {
			t.Fatalf("expected a structured location without its storage field: %s", body)
		}
	}
	check(call("GET", "/api/me/frames/1", "", member), 404)
	check(call("GET", fmt.Sprintf("/media/thumb/%d.jpg", anchor), "", nil), 200)
	check(call("GET", "/media/frame/1.jpg", "", member), 404)
	check(call("GET", "/media/frame/1.jpg", "", owner), 200)
	check(call("GET", fmt.Sprintf("/media/crop/%d.jpg", pending), "", nil), 404)
	check(call("GET", fmt.Sprintf("/media/crop/%d.jpg", pending), "", member), 200)
	check(call("GET", "/api/community", "", member), 200)
	check(call("POST", topic+"/vote", `{"choice":"999"}`, member), 400)

	var successes atomic.Int32
	var group sync.WaitGroup
	for range 32 {
		group.Go(func() {
			result := call("POST", topic+"/vote", `{"choice":"new"}`, member)
			switch result.Code {
			case 200:
				successes.Add(1)
			case 409:
			default:
				t.Errorf("concurrent vote got %d: %s", result.Code, result.Body.String())
			}
		})
	}
	group.Wait()
	if successes.Load() != 1 {
		t.Fatalf("expected one accepted vote, got %d", successes.Load())
	}
	check(call("POST", topic+"/vote", `{"choice":"unclear"}`, owner), 200)

	if _, err := db.Exec(ctx, "UPDATE community_topics SET closes="+epochSeconds+" WHERE sighting_id=$1", pending); err != nil {
		t.Fatal(err)
	}
	for range 8 {
		group.Go(func() {
			if err := s.closeDue(ctx); err != nil {
				t.Error(err)
			}
		})
	}
	group.Wait()
	check(call("POST", topic+"/vote", `{"choice":"new"}`, member), 409)
	var outcome string
	var notices int
	if err := db.QueryRow(ctx, `SELECT result,(SELECT count(*) FROM community_notifications WHERE sighting_id=$1)
        FROM community_topics WHERE sighting_id=$1`, pending).Scan(&outcome, &notices); err != nil || outcome != "tie" || notices != 1 {
		t.Fatalf("unexpected close: %q notices %d err %v", outcome, notices, err)
	}
	if body := check(call("GET", "/api/me", "", owner), 200); !strings.Contains(body, "请重新拍摄这次目击") {
		t.Fatal("owner's retake notice missing")
	}
	if body := check(call("GET", "/api/me", "", member), 200); strings.Contains(body, "请重新拍摄这次目击") {
		t.Fatal("another user's retake notice was disclosed")
	}

	private := makeSighting("c", &catID)
	if _, err := db.Exec(ctx, `INSERT INTO community_topics(sighting_id,state,cat_id,options,distribution,calibrated,result)
        VALUES($1,'private_name',$2,'[]','{"new":0.8,"unclear":0.2}',0,'new')`, private, catID); err != nil {
		t.Fatal(err)
	}
	privateName := fmt.Sprintf("/api/community/%d/name", private)
	check(call("POST", privateName, `{"name":"猫猫"}`, member), 403)
	check(call("POST", privateName, `{"name":"饽饽"}`, owner), 200)
	check(call("POST", privateName, `{"name":"其他"}`, owner), 409)
	if body := check(call("GET", "/api/me", "", owner), 200); !strings.Contains(body, "校园寻猫员") || !strings.Contains(body, "猫名题签") {
		t.Fatal("new cat badges were not returned")
	}

	if _, err := db.Exec(ctx, "DELETE FROM sessions WHERE user_id=$1", memberID); err != nil {
		t.Fatal(err)
	}
	check(call("GET", "/api/community", "", member), 401)
}

func TestPrivateVisionStaysLocal(t *testing.T) {
	t.Setenv("CAMPUS_VISION_URL", "http://example.org:8765")
	t.Setenv("CAMPUS_VISION_KEY", strings.Repeat("t", 32))
	if visionConfig().origin != "" {
		t.Fatal("accepted nonlocal worker origin")
	}
	s := &server{}
	rr := httptest.NewRecorder()
	s.routes().ServeHTTP(rr, httptest.NewRequest("GET", "/internal/v1/prepare-upload", nil))
	if rr.Code != 404 {
		t.Fatalf("internal endpoint returned %d", rr.Code)
	}
}
