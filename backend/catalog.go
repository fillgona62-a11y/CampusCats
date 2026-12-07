package main

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"os"
	"path/filepath"
	"regexp"
	"strconv"
	"strings"
	"time"

	"github.com/jackc/pgx/v5"
	"golang.org/x/text/cases"
)

type dbQuery interface {
	Query(context.Context, string, ...any) (pgx.Rows, error)
	QueryRow(context.Context, string, ...any) pgx.Row
}

func queryMaps(ctx context.Context, db dbQuery, query string, args ...any) ([]map[string]any, error) {
	rows, err := db.Query(ctx, query, args...)
	if err != nil {
		return nil, err
	}
	result, err := pgx.CollectRows(rows, pgx.RowToMap)
	if result == nil && err == nil {
		result = []map[string]any{}
	}
	return result, err
}

func readCatalog(ctx context.Context, db dbQuery, id *int64) ([]map[string]any, error) {
	result, err := queryMaps(ctx, db, `
        WITH ranked AS (
          SELECT s.id,s.cat_id,f.area,f.observed_at,
                 COUNT(*) OVER (PARTITION BY s.cat_id) AS sightings,
                 ROW_NUMBER() OVER (PARTITION BY s.cat_id ORDER BY f.observed_at DESC,s.id DESC) AS priority
          FROM sightings s JOIN frames f ON f.id=s.frame_id
          WHERE s.status='confirmed' AND ($1::bigint IS NULL OR s.cat_id=$1)
        )
        SELECT c.id,c.name,c.coat,c.breed,c.sex,c.neutered,c.care_status,c.temperament,
               cs.id AS cover_sighting_id,COALESCE(cs.id,r.id) AS sid,
               r.area,r.observed_at AS last_seen,r.sightings
        FROM ranked r
        JOIN cats c ON c.id=r.cat_id
        LEFT JOIN sightings cs ON cs.id=c.cover_sighting_id AND cs.cat_id=c.id AND cs.status='confirmed'
        WHERE r.priority=1 ORDER BY r.observed_at DESC,c.id`, id)
	if err != nil {
		return nil, err
	}
	rows, err := db.Query(ctx, "SELECT cat_id,name FROM aliases WHERE status='approved' AND ($1::bigint IS NULL OR cat_id=$1) ORDER BY id", id)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	aliases := map[int64][]string{}
	for rows.Next() {
		var id int64
		var name string
		if err := rows.Scan(&id, &name); err != nil {
			return nil, err
		}
		aliases[id] = append(aliases[id], name)
	}
	if err := rows.Err(); err != nil {
		return nil, err
	}
	for _, cat := range result {
		cat["breed_status"] = "unknown"
		if cat["breed"] != "" {
			cat["breed_status"] = "verified"
		}
		names := aliases[cat["id"].(int64)]
		if names == nil {
			names = []string{}
		}
		cat["aliases"] = names
		cat["photo_url"] = fmt.Sprintf("/media/crop/%d.jpg", cat["sid"])
		cat["thumbnail_url"] = fmt.Sprintf("/media/thumb/%d.jpg", cat["sid"])
		delete(cat, "sid")
	}
	return result, nil
}

func (s *server) home(w http.ResponseWriter, r *http.Request) error {
	u, err := s.currentUser(r)
	if err != nil {
		return err
	}
	ctx := r.Context()
	if err := s.closeDue(ctx); err != nil {
		return err
	}
	tx, err := s.db.BeginTx(ctx, pgx.TxOptions{IsoLevel: pgx.RepeatableRead, AccessMode: pgx.ReadOnly})
	if err != nil {
		return err
	}
	defer tx.Rollback(context.Background())
	cats, err := readCatalog(ctx, tx, nil)
	if err != nil {
		return err
	}
	var pending int64
	if err := tx.QueryRow(ctx, "SELECT count(*) FROM sightings WHERE status='pending'").Scan(&pending); err != nil {
		return err
	}
	cutoff := isoUTC(time.Now().Add(-30 * 24 * time.Hour))
	active := 0
	for _, cat := range cats {
		if cat["last_seen"].(string) >= cutoff {
			active++
		}
	}
	result := map[string]any{"stats": map[string]any{"cats": len(cats), "active": active, "pending": pending}, "cats": cats}
	if u != nil {
		n, err := readInbox(ctx, tx, u.ID)
		if err != nil {
			return err
		}
		result["community_inbox"] = n
	}
	if err := tx.Commit(ctx); err != nil {
		return err
	}
	writeJSON(w, http.StatusOK, result)
	return nil
}

const journalSelect = `SELECT s.id,s.cat_id,c.name AS cat_name,f.observed_at,f.area,f.note
    FROM sightings s JOIN frames f ON f.id=s.frame_id JOIN cats c ON c.id=s.cat_id WHERE s.status='confirmed'`

func (s *server) journal(w http.ResponseWriter, r *http.Request) error {
	u, err := s.currentUser(r)
	if err != nil {
		return err
	}
	ctx := r.Context()
	rows, err := queryMaps(ctx, s.db, journalSelect+" ORDER BY f.observed_at DESC,s.id DESC LIMIT 16")
	if err != nil {
		return err
	}
	result := map[string]any{"recent": rows, "favorite": nil}
	if u != nil {
		latest, err := queryMaps(ctx, s.db, journalSelect+` AND EXISTS
            (SELECT 1 FROM cat_favorites b WHERE b.user_id=$1 AND b.cat_id=c.id)
            ORDER BY f.observed_at DESC,s.id DESC LIMIT 1`, u.ID)
		if err != nil {
			return err
		}
		if len(latest) > 0 {
			result["favorite"] = latest[0]
		}
		p, err := s.db.Query(ctx, "SELECT cat_id FROM cat_favorites WHERE user_id=$1", u.ID)
		if err != nil {
			return err
		}
		ids, err := pgx.CollectRows(p, pgx.RowTo[int64])
		if err != nil {
			return err
		}
		if ids == nil {
			ids = []int64{}
		}
		result["favorite_ids"] = ids
	}
	writeJSON(w, http.StatusOK, result)
	return nil
}

const sightingSelect = `SELECT s.id,s.box,s.analysis,s.status,s.cat_id,s.suggested_cat_id,c.name AS cat_name,
    CASE WHEN a.sighting_id IS NOT NULL OR (s.analysis::jsonb->>'machine_linked') IN ('1','true') THEN 'automatic'
         WHEN s.status='confirmed' THEN 'reviewed' END AS identity_source,
    f.id AS frame_id,f.observed_at,f.area,f.note,f.latitude,f.longitude,f.location_accuracy,f.location_json
    FROM sightings s JOIN frames f ON f.id=s.frame_id LEFT JOIN cats c ON c.id=s.cat_id
    LEFT JOIN auto_identity a ON a.sighting_id=s.id`

func serializePublicSightings(rows []map[string]any) {
	for _, row := range rows {
		delete(row, "frame_id")
		delete(row, "suggested_cat_id")
		delete(row, "analysis")
		putSightingLocation(row)
		row["box"] = json.RawMessage(row["box"].(string))
		row["photo_url"] = fmt.Sprintf("/media/crop/%d.jpg", row["id"])
		row["candidates"] = []any{}
	}
}

func (s *server) cat(w http.ResponseWriter, r *http.Request) error {
	id, err := pathID(r)
	if err != nil {
		return err
	}
	u, err := s.currentUser(r)
	if err != nil {
		return err
	}
	ctx := r.Context()
	if err := s.closeDue(ctx); err != nil {
		return err
	}
	tx, err := s.db.BeginTx(ctx, pgx.TxOptions{IsoLevel: pgx.RepeatableRead, AccessMode: pgx.ReadOnly})
	if err != nil {
		return err
	}
	defer tx.Rollback(context.Background())
	catalog, err := readCatalog(ctx, tx, &id)
	if err != nil {
		return err
	}
	if len(catalog) == 0 {
		return problem(http.StatusNotFound, "档案不存在或已撤回。")
	}
	cat := catalog[0]
	if u != nil {
		if u.Role == "reviewer" {
			var evidence string
			if err := tx.QueryRow(ctx, "SELECT evidence FROM cats WHERE id=$1", id).Scan(&evidence); err != nil {
				return err
			}
			cat["evidence"] = evidence
		}
		var saved bool
		if err := tx.QueryRow(ctx, "SELECT EXISTS(SELECT 1 FROM cat_favorites WHERE user_id=$1 AND cat_id=$2)", u.ID, id).Scan(&saved); err != nil {
			return err
		}
		cat["saved"] = saved
	}
	result, err := queryMaps(ctx, tx, sightingSelect+" WHERE s.cat_id=$1 ORDER BY f.observed_at DESC,s.id DESC", id)
	if err != nil {
		return err
	}
	serializePublicSightings(result)
	if err := tx.Commit(ctx); err != nil {
		return err
	}
	writeJSON(w, http.StatusOK, map[string]any{"cat": cat, "sightings": result})
	return nil
}

func (s *server) favorite(w http.ResponseWriter, r *http.Request) error {
	u, err := s.requireUser(r)
	if err != nil {
		return err
	}
	id, err := pathID(r)
	if err != nil {
		return err
	}
	var body map[string]any
	if err := readJSON(w, r, 16384, &body); err != nil {
		return err
	}
	saved, valid := body["saved"].(bool)
	if !valid {
		return problem(http.StatusBadRequest, "请选择收藏或取消收藏。")
	}
	ctx := r.Context()
	tx, err := writeTx(ctx, s.db)
	if err != nil {
		return err
	}
	defer tx.Rollback(context.Background())
	if saved {
		var exists bool
		if err := tx.QueryRow(ctx, "SELECT EXISTS(SELECT 1 FROM sightings WHERE cat_id=$1 AND status='confirmed')", id).Scan(&exists); err != nil {
			return err
		}
		if !exists {
			return pgx.ErrNoRows
		}
		_, err = tx.Exec(ctx, "INSERT INTO cat_favorites(user_id,cat_id) VALUES($1,$2) ON CONFLICT DO NOTHING", u.ID, id)
	} else {
		_, err = tx.Exec(ctx, "DELETE FROM cat_favorites WHERE user_id=$1 AND cat_id=$2", u.ID, id)
	}
	if err != nil {
		return err
	}
	if err := tx.Commit(ctx); err != nil {
		return err
	}
	writeJSON(w, http.StatusOK, map[string]bool{"saved": saved})
	return nil
}

func (s *server) mapConfig(w http.ResponseWriter, _ *http.Request) error {
	writeJSON(w, http.StatusOK, map[string]any{
		"amap_key":          strings.TrimSpace(os.Getenv("AMAP_JS_KEY")),
		"amap_service_host": strings.TrimSpace(os.Getenv("AMAP_SERVICE_HOST")),
		"center":            []float64{123.493886, 41.727829},
	})
	return nil
}

func (s *server) mapSightings(w http.ResponseWriter, r *http.Request) error {
	u, err := s.currentUser(r)
	if err != nil {
		return err
	}
	var uid *int64
	if u != nil {
		uid = &u.ID
	}
	rows, err := queryMaps(r.Context(), s.db, `SELECT s.id,s.cat_id,s.status,c.name AS cat_name,c.coat,
          f.area,f.note,f.observed_at,f.latitude,f.longitude,f.location_accuracy,f.location_json
        FROM sightings s JOIN frames f ON f.id=s.frame_id LEFT JOIN cats c ON c.id=s.cat_id
        WHERE ((f.latitude IS NOT NULL AND f.longitude IS NOT NULL) OR f.location_json IS NOT NULL)
          AND (s.status='confirmed' OR (s.status='pending' AND f.user_id=$1::bigint))
        ORDER BY f.observed_at DESC,s.id DESC LIMIT 300`, uid)
	if err != nil {
		return err
	}
	for _, row := range rows {
		putSightingLocation(row)
		row["photo_url"] = fmt.Sprintf("/media/crop/%d.jpg", row["id"])
		row["thumbnail_url"] = fmt.Sprintf("/media/thumb/%d.jpg", row["id"])
	}
	writeJSON(w, http.StatusOK, map[string]any{"sightings": rows})
	return nil
}

var syluPresetAreas = []string{
	"图书馆（琴园环路）", "兵器博物馆 / 兵器广场", "志学堂", "教学楼区", "餐饮服务中心（食堂）",
	"学生生活区（宿舍）", "体育场 / 操场", "琴园绿地", "北门（汇泉东路）", "南门（南屏中路）",
}

func readAreas(ctx context.Context, db dbQuery) (map[string][]string, error) {
	rows, err := db.Query(ctx, "SELECT name FROM campus_areas ORDER BY sort_order,name")
	if err != nil {
		return nil, err
	}
	canonical, err := pgx.CollectRows(rows, pgx.RowTo[string])
	if err != nil {
		return nil, err
	}
	if canonical == nil {
		canonical = []string{}
	}
	rows, err = db.Query(ctx, `
        SELECT area FROM (
            SELECT f.area,count(*) AS cnt FROM frames f
            JOIN sightings s ON s.frame_id=f.id WHERE s.status='confirmed' GROUP BY f.area
            UNION ALL
            SELECT area,count(*) AS cnt FROM spot_checks WHERE state='done' GROUP BY area
        ) AS observations GROUP BY area ORDER BY SUM(cnt) DESC,area`)
	if err != nil {
		return nil, err
	}
	observed, err := pgx.CollectRows(rows, pgx.RowTo[string])
	if err != nil {
		return nil, err
	}
	seen := map[string]bool{}
	fold := cases.Fold()
	areas := append([]string{}, canonical...)
	for _, area := range canonical {
		seen[fold.String(area)] = true
	}
	buildingNames := make([]string, 0, len(campusPlaces.Buildings))
	for _, building := range campusPlaces.Buildings {
		if building.Name != "" {
			buildingNames = append(buildingNames, building.Name)
		}
	}
	for _, entries := range [][]string{observed, buildingNames, syluPresetAreas} {
		for _, area := range entries {
			norm := fold.String(area)
			if area != "" && !seen[norm] {
				seen[norm] = true
				areas = append(areas, area)
			}
		}
	}
	return map[string][]string{"canonical": canonical, "preset": syluPresetAreas, "areas": areas}, nil
}

func (s *server) areas(w http.ResponseWriter, r *http.Request) error {
	result, err := readAreas(r.Context(), s.db)
	if err != nil {
		return err
	}
	writeJSON(w, http.StatusOK, result)
	return nil
}

var mediaID = regexp.MustCompile(`^[0-9]{1,18}\.jpg$`)
var mediaName = regexp.MustCompile(`^[0-9a-f]{64}\.jpg$`)

func (s *server) media(w http.ResponseWriter, r *http.Request) error {
	kind, name := r.PathValue("kind"), r.PathValue("file")
	notFound := problem(http.StatusNotFound, "照片不存在。")
	if (kind != "frame" && kind != "crop" && kind != "thumb") || !mediaID.MatchString(name) {
		return notFound
	}
	id, _ := strconv.ParseInt(strings.TrimSuffix(name, ".jpg"), 10, 64)
	u, err := s.currentUser(r)
	if err != nil {
		return err
	}
	ctx := r.Context()
	var filename, status string
	var owner int64
	var public, shared bool
	if kind == "frame" {
		err = s.db.QueryRow(ctx, "SELECT image,user_id FROM frames WHERE id=$1", id).Scan(&filename, &owner)
	} else {
		source := "s.crop"
		if kind == "thumb" {
			source = "coalesce(t.image,s.crop)"
		}
		err = s.db.QueryRow(ctx, `SELECT `+source+`,s.status,f.user_id,
            s.status='pending' AND EXISTS(SELECT 1 FROM community_topics p
              WHERE p.sighting_id=s.id AND p.state='poll' AND p.closes>`+epochSeconds+`)
            FROM sightings s JOIN frames f ON f.id=s.frame_id
            LEFT JOIN thumbnails t ON t.sighting_id=s.id WHERE s.id=$1`, id).Scan(&filename, &status, &owner, &shared)
		public = status == "confirmed"
	}
	if errors.Is(err, pgx.ErrNoRows) {
		return notFound
	}
	if err != nil {
		return err
	}
	if !public && (u == nil || (!shared && u.ID != owner && u.Role != "reviewer")) {
		return notFound
	}
	if !mediaName.MatchString(filename) {
		return notFound
	}
	if public {
		etag := `"` + filename + `"`
		w.Header().Set("Cache-Control", "public, max-age=3600, stale-while-revalidate=86400")
		w.Header().Set("ETag", etag)
		for _, entry := range strings.Split(r.Header.Get("If-None-Match"), ",") {
			if strings.TrimSpace(entry) == etag {
				w.WriteHeader(http.StatusNotModified)
				return nil
			}
		}
	} else {
		w.Header().Set("Cache-Control", "private, no-store")
	}
	if s.accelMedia {
		w.Header().Set("Content-Type", "image/jpeg")
		w.Header().Set("X-Accel-Redirect", "/_campus_media/"+filename)
		w.WriteHeader(http.StatusOK)
		return nil
	}
	file, err := os.Open(filepath.Join(s.mediaDir, filename))
	if errors.Is(err, os.ErrNotExist) {
		w.Header().Del("ETag")
		w.Header().Set("Cache-Control", "no-store")
		return problem(http.StatusNotFound, "照片已撤回或暂不可用。")
	}
	if err != nil {
		return err
	}
	defer file.Close()
	info, err := file.Stat()
	if err != nil {
		return err
	}
	w.Header().Set("Content-Type", "image/jpeg")
	w.Header().Set("Content-Length", strconv.FormatInt(info.Size(), 10))
	w.WriteHeader(http.StatusOK)
	if r.Method != http.MethodHead {
		_, _ = io.Copy(w, file)
	}
	return nil
}
