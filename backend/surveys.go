package main

import (
	"context"
	"encoding/json"
	"errors"
	"net/http"
	"regexp"
	"strings"
	"time"

	"github.com/jackc/pgx/v5"
)

const surveyDuration = 600

var surveyKey = regexp.MustCompile(`^[A-Za-z0-9_-]+$`)
var campusTime = time.FixedZone("Asia/Shanghai", 8*3600)

func (s *server) surveys(w http.ResponseWriter, r *http.Request) error {
	u, err := s.currentUser(r)
	if err != nil {
		return err
	}
	local := time.Now().In(campusTime)
	daysFromMonday := (int(local.Weekday()) + 6) % 7
	monday := time.Date(local.Year(), local.Month(), local.Day(), 0, 0, 0, 0, campusTime).AddDate(0, 0, -daysFromMonday)
	ctx := r.Context()
	tx, err := s.db.BeginTx(ctx, pgx.TxOptions{IsoLevel: pgx.RepeatableRead, AccessMode: pgx.ReadOnly})
	if err != nil {
		return err
	}
	defer tx.Rollback(context.Background())
	areas, err := queryMaps(ctx, tx, `WITH known(area) AS (
        SELECT area FROM spot_checks WHERE state='done'
        UNION SELECT f.area FROM frames f WHERE EXISTS
            (SELECT 1 FROM sightings s WHERE s.frame_id=f.id AND s.status='confirmed')
        UNION SELECT name FROM campus_areas
    ), weeks AS (
        SELECT area, count(*) FILTER(WHERE started>=$1) AS visits,
               count(*) FILTER(WHERE started>=$1 AND peak>0) AS seen,
               max(peak) FILTER(WHERE started>=$1) AS peak,
               count(*) FILTER(WHERE started<$1) AS previous_visits,
               count(*) FILTER(WHERE started<$1 AND peak>0) AS previous_seen
        FROM spot_checks WHERE state='done' AND started BETWEEN $2 AND $3 GROUP BY area
    )
    SELECT k.area, coalesce(w.visits,0) AS visits, coalesce(w.seen,0) AS seen, w.peak,
           coalesce(w.previous_visits,0) AS previous_visits,coalesce(w.previous_seen,0) AS previous_seen
    FROM known k LEFT JOIN weeks w ON w.area=k.area ORDER BY visits,k.area`, monday.Unix(), monday.AddDate(0, 0, -7).Unix(), local.Unix())
	if err != nil {
		return err
	}
	result := map[string]any{"areas": areas, "week_start": monday.Format("2006-01-02"), "now": local.Unix(),
		"duration": surveyDuration, "active": nil, "recent": []any{}}
	if u != nil {
		active, err := queryMaps(ctx, tx, "SELECT id,area,started FROM spot_checks WHERE user_id=$1 AND state='active'", u.ID)
		if err != nil {
			return err
		}
		if len(active) != 0 {
			result["active"] = active[0]
		}
		recent, err := queryMaps(ctx, tx, `SELECT id,area,started,peak FROM spot_checks
            WHERE user_id=$1 AND state='done' ORDER BY started DESC,id DESC LIMIT 10`, u.ID)
		if err != nil {
			return err
		}
		result["recent"] = recent
	}
	if err := tx.Commit(ctx); err != nil {
		return err
	}
	writeJSON(w, http.StatusOK, result)
	return nil
}

func (s *server) surveyStart(w http.ResponseWriter, r *http.Request) error {
	u, err := s.requireUser(r)
	if err != nil {
		return err
	}
	var body map[string]any
	if err := readJSON(w, r, 16384, &body); err != nil {
		return err
	}
	area, err := field(body, "area", 60, true)
	if err != nil {
		return err
	}
	area = strings.Join(strings.Fields(area), " ")
	key, err := field(body, "request_id", 80, true)
	if err != nil {
		return err
	}
	if !surveyKey.MatchString(key) || strings.ContainsFunc(area, func(r rune) bool { return r < 32 }) {
		return problem(http.StatusBadRequest, "请检查区域和提交编号。")
	}
	ctx := r.Context()
	tx, err := writeTx(ctx, s.db)
	if err != nil {
		return err
	}
	defer tx.Rollback(context.Background())
	var id int64
	var prior string
	err = tx.QueryRow(ctx, "SELECT id,area FROM spot_checks WHERE user_id=$1 AND request_id=$2", u.ID, key).Scan(&id, &prior)
	if err == nil {
		if prior != area {
			return problem(http.StatusConflict, "该提交编号已用于另一个区域。")
		}
	} else if errors.Is(err, pgx.ErrNoRows) {
		var active bool
		if err := tx.QueryRow(ctx, "SELECT EXISTS(SELECT 1 FROM spot_checks WHERE user_id=$1 AND state='active')", u.ID).Scan(&active); err != nil {
			return err
		}
		if active {
			return problem(http.StatusConflict, "已有一次进行中的观察，请刷新页面继续。")
		}
		if err := tx.QueryRow(ctx, "INSERT INTO spot_checks(user_id,request_id,area,started,state) VALUES($1,$2,$3,"+epochSeconds+",'active') RETURNING id", u.ID, key, area).Scan(&id); err != nil {
			return err
		}
	} else {
		return err
	}
	if err := tx.Commit(ctx); err != nil {
		return err
	}
	writeJSON(w, http.StatusOK, map[string]int64{"id": id})
	return nil
}

func (s *server) surveyUpdate(w http.ResponseWriter, r *http.Request, action string) error {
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
	ctx := r.Context()
	tx, err := writeTx(ctx, s.db)
	if err != nil {
		return err
	}
	defer tx.Rollback(context.Background())
	var state string
	var started, now int64
	var peak *int
	if err := tx.QueryRow(ctx, "SELECT state,started,peak,"+epochSeconds+" FROM spot_checks WHERE user_id=$1 AND id=$2 FOR UPDATE", u.ID, id).Scan(&state, &started, &peak, &now); err != nil {
		return err
	}
	if action == "withdraw" {
		_, err = tx.Exec(ctx, "UPDATE spot_checks SET state='withdrawn',peak=NULL WHERE id=$1", id)
	} else {
		n, valid := body["peak"].(json.Number)
		amount, parseErr := n.Int64()
		if !valid || parseErr != nil || amount < 0 || amount > 999 {
			return problem(http.StatusBadRequest, "请填写同时看见的最多只数，取 0 到 999 之间的整数。")
		}
		if state == "done" && peak != nil && *peak == int(amount) {
			writeJSON(w, http.StatusOK, map[string]bool{"ok": true})
			return nil
		}
		if state != "active" {
			return problem(http.StatusConflict, "这次观察已经结束，请刷新查看记录。")
		}
		if now < started+surveyDuration {
			return problem(http.StatusConflict, "请观察满十分钟再提交。")
		}
		_, err = tx.Exec(ctx, "UPDATE spot_checks SET state='done',peak=$1 WHERE id=$2", int(amount), id)
	}
	if err != nil {
		return err
	}
	if err := tx.Commit(ctx); err != nil {
		return err
	}
	writeJSON(w, http.StatusOK, map[string]bool{"ok": true})
	return nil
}
