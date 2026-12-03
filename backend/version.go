package main

import (
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"io"
	"net/http"
	"os"
	"path/filepath"
	"sync"
)

type apkCache struct {
	sync.Mutex
	info os.FileInfo
	hash string
}

func (cache *apkCache) digest(path string) (string, error) {
	file, err := os.Open(path)
	if err != nil {
		return "", err
	}
	defer file.Close()
	info, err := file.Stat()
	if err != nil {
		return "", err
	}
	cache.Lock()
	defer cache.Unlock()
	if cache.info != nil && os.SameFile(cache.info, info) && cache.info.Size() == info.Size() && cache.info.ModTime().Equal(info.ModTime()) {
		return cache.hash, nil
	}
	sum := sha256.New()
	if _, err := io.Copy(sum, file); err != nil {
		return "", err
	}
	cache.info, cache.hash = info, hex.EncodeToString(sum.Sum(nil))
	return cache.hash, nil
}

func (s *server) appVersion(w http.ResponseWriter, r *http.Request) error {
	var release struct {
		Code    int64  `json:"version_code"`
		Version string `json:"version_name"`
		Signer  string `json:"signer_sha256"`
		Digest  string `json:"apk_sha256"`
	}
	const file = "CampusCats-Android.apk"
	unavailable := problem(http.StatusServiceUnavailable, "安卓更新暂不可用，请稍后再试。")
	manifest, err := os.ReadFile(filepath.Join(s.downloadsDir, "android-release.json"))
	if err != nil || json.Unmarshal(manifest, &release) != nil || release.Code < 1 || release.Version == "" ||
		!mediaName.MatchString(release.Signer+".jpg") || !mediaName.MatchString(release.Digest+".jpg") {
		return unavailable
	}
	hash, err := s.apk.digest(filepath.Join(s.downloadsDir, file))
	if err != nil || hash != release.Digest {
		return unavailable
	}
	writeJSON(w, http.StatusOK, map[string]any{"version_code": release.Code, "version_name": release.Version,
		"signer_sha256": release.Signer, "apk_url": "/downloads/" + file + "?sha256=" + release.Digest})
	return nil
}
