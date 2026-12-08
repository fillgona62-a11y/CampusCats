package main

import (
	"crypto/sha256"
	"errors"
	"fmt"
	"io"
	"io/fs"
	"net/http"
	"os"
	"path"
	"strings"
	"time"
)

func (s *server) static(w http.ResponseWriter, r *http.Request) error {
	name := strings.TrimPrefix(r.URL.Path, "/")
	if name == "" {
		name = "index.html"
	}
	switch name {
	case "api", "media", "internal":
		return problem(http.StatusNotFound, "接口不存在。")
	}
	for _, prefix := range []string{"api/", "media/", "internal/"} {
		if strings.HasPrefix(name, prefix) {
			return problem(http.StatusNotFound, "接口不存在。")
		}
	}
	if !fs.ValidPath(name) || strings.Contains(name, "\\") {
		return problem(http.StatusNotFound, "文件不存在。")
	}
	for _, component := range strings.Split(name, "/") {
		if strings.HasPrefix(component, ".") {
			return problem(http.StatusNotFound, "文件不存在。")
		}
	}
	directory := s.webDir
	cache := "no-store"
	downloadContentType := ""
	switch name {
	case "downloads/CampusCats-Android.apk":
		downloadContentType = "application/vnd.android.package-archive"
	case "downloads/CampusCats-iOS-Xcode.zip":
		downloadContentType = "application/zip"
	case "downloads/android-release.json":
		downloadContentType = "application/json"
	case "manifest.webmanifest":
		w.Header().Set("Content-Type", "application/manifest+json")
	}
	if downloadContentType != "" {
		directory = s.downloadsDir
		name = path.Base(name)
		cache = "no-cache"
	}
	if strings.HasSuffix(name, ".js") {
		w.Header().Set("Content-Type", "text/javascript; charset=utf-8")
	}
	root, err := os.OpenRoot(directory)
	if err != nil {
		if errors.Is(err, os.ErrNotExist) {
			return problem(http.StatusNotFound, "文件不存在。")
		}
		return err
	}
	defer root.Close()
	file, err := root.Open(name)
	if err != nil {
		if errors.Is(err, os.ErrNotExist) || errors.Is(err, os.ErrPermission) {
			return problem(http.StatusNotFound, "文件不存在。")
		}
		return err
	}
	defer file.Close()
	info, err := file.Stat()
	if err != nil {
		return err
	}
	if !info.Mode().IsRegular() {
		return problem(http.StatusNotFound, "文件不存在。")
	}
	if downloadContentType != "" {
		w.Header().Set("Content-Disposition", "attachment")
		w.Header().Set("Content-Type", downloadContentType)
	}
	modified := info.ModTime()
	ext := path.Ext(name)
	if ext == ".html" || ext == ".js" || ext == ".css" {
		// Release archives may have identical timestamps across different web shells.
		modified = time.Time{}
	}
	if name == "index.html" || name == "manifest.webmanifest" ||
		!strings.Contains(name, "/") && (ext == ".js" || ext == ".css") {
		// A release can replace an asset with bytes of the same length and modification time.
		hash := sha256.New()
		if _, err := io.Copy(hash, file); err != nil {
			return err
		}
		if _, err := file.Seek(0, io.SeekStart); err != nil {
			return err
		}
		modified = time.Time{}
		w.Header().Set("ETag", fmt.Sprintf(`"%x"`, hash.Sum(nil)))
		cache = "no-cache"
	}
	w.Header().Set("Cache-Control", cache)
	http.ServeContent(w, r, name, modified, file)
	return nil
}
