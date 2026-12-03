package main

import (
	"errors"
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
	switch name {
	case "downloads/CampusCats-Android.apk", "downloads/CampusCats-iOS-Xcode.zip":
		directory = s.downloadsDir
		name = path.Base(name)
		cache = "no-cache"
	case "manifest.webmanifest":
		w.Header().Set("Content-Type", "application/manifest+json")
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
	if cache == "no-cache" {
		w.Header().Set("Content-Disposition", "attachment")
		if strings.HasSuffix(name, ".apk") {
			w.Header().Set("Content-Type", "application/vnd.android.package-archive")
		} else {
			w.Header().Set("Content-Type", "application/zip")
		}
	}
	w.Header().Set("Cache-Control", cache)
	modified := info.ModTime()
	if ext := path.Ext(name); ext == ".html" || ext == ".js" || ext == ".css" {
		// Release archives may have identical timestamps across different web shells.
		modified = time.Time{}
	}
	http.ServeContent(w, r, name, modified, file)
	return nil
}
