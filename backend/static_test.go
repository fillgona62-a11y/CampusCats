package main

import (
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"testing"
	"time"
)

func TestStaticShellETagChangesWithFileContent(t *testing.T) {
	server := server{webDir: t.TempDir()}
	file := filepath.Join(server.webDir, "app.js")
	releaseTime := time.Unix(1_700_000_000, 0)
	writeAsset := func(body string) {
		t.Helper()
		if err := os.WriteFile(file, []byte(body), 0o600); err != nil {
			t.Fatal(err)
		}
		if err := os.Chtimes(file, releaseTime, releaseTime); err != nil {
			t.Fatal(err)
		}
	}
	fetch := func(etag string) *httptest.ResponseRecorder {
		t.Helper()
		request := httptest.NewRequest(http.MethodGet, "/app.js", nil)
		request.Header.Set("If-None-Match", etag)
		response := httptest.NewRecorder()
		if err := server.static(response, request); err != nil {
			t.Fatal(err)
		}
		return response
	}

	writeAsset("export const revision = 1;")
	initial := fetch("")
	etag := initial.Header().Get("ETag")
	if initial.Code != http.StatusOK || etag == "" || initial.Header().Get("Cache-Control") != "no-cache" {
		t.Fatalf("first response = %d %v", initial.Code, initial.Header())
	}
	if unchanged := fetch(etag); unchanged.Code != http.StatusNotModified || unchanged.Body.Len() != 0 {
		t.Fatalf("unchanged response = %d %q", unchanged.Code, unchanged.Body.String())
	}

	writeAsset("export const revision = 2;")
	updated := fetch(etag)
	if updated.Code != http.StatusOK || updated.Header().Get("ETag") == etag ||
		updated.Body.String() != "export const revision = 2;" {
		t.Fatalf("updated response = %d %v %q", updated.Code, updated.Header(), updated.Body.String())
	}
}
