package main

import (
	"context"
	"encoding/json"
	"fmt"
	"net/http"
	"strconv"
	"time"

	"github.com/jackc/pgx/v5"
)

func (s *server) me(w http.ResponseWriter, r *http.Request) error {
	u, err := s.currentUser(r)
	if err != nil {
		return err
	}
	if u == nil {
		writeJSON(w, http.StatusOK, map[string]any{"user": nil, "sightings": []any{}, "reunions": []any{}})
		return nil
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
	sightings, err := queryMaps(ctx, tx, sightingSelect+" WHERE f.user_id=$1 ORDER BY f.observed_at DESC,s.id DESC", u.ID)
	if err != nil {
		return err
	}
	pending := false
	for _, row := range sightings {
		var analysis struct {
			Warnings         json.RawMessage
			CoatHint         string          `json:"coat_hint"`
			IdentityEstimate json.RawMessage `json:"identity_estimate"`
			Usable           bool
		}
		if err := json.Unmarshal([]byte(row["analysis"].(string)), &analysis); err != nil {
			return err
		}
		if analysis.Usable && row["status"] == "pending" {
			pending = true
		}
		delete(row, "analysis")
		putSightingLocation(row)
		row["box"] = json.RawMessage(row["box"].(string))
		row["photo_url"] = fmt.Sprintf("/media/crop/%d.jpg", row["id"])
		row["frame_url"] = fmt.Sprintf("/media/frame/%d.jpg", row["frame_id"])
		row["candidates"] = []any{}
		row["quality"] = analysis.Warnings
		row["coat_hint"] = analysis.CoatHint
		if analysis.IdentityEstimate != nil {
			row["identity_estimate"] = analysis.IdentityEstimate
		}
	}
	reunion, err := readReunions(ctx, tx, u.ID)
	if err != nil {
		return err
	}
	badges, err := readBadgeCatalog(ctx, tx, u.ID)
	if err != nil {
		return err
	}
	profile, err := readUserProfile(ctx, tx, u.ID)
	if err != nil {
		return err
	}
	inbox, err := readInbox(ctx, tx, u.ID)
	if err != nil {
		return err
	}
	notifications, err := readRetakeNotifications(ctx, tx, u.ID)
	if err != nil {
		return err
	}
	if err := tx.Commit(ctx); err != nil {
		return err
	}
	if pending {
		rankingDeadline, cancel := context.WithTimeout(ctx, 4*time.Second)
		defer cancel()
		endpoint := visionConfig()
		var rankings map[string]json.RawMessage
		if endpoint.call(r.WithContext(rankingDeadline), "me-candidates", map[string]int64{"_user_id": u.ID}, &rankings) == nil {
			for _, row := range sightings {
				if choices := rankings[strconv.FormatInt(row["id"].(int64), 10)]; row["status"] == "pending" && choices != nil {
					row["candidates"] = choices
				}
			}
		}
	}
	writeJSON(w, http.StatusOK, map[string]any{"user": u, "sightings": sightings, "reunions": reunion,
		"badges": unlockedBadges(badges), "badge_catalog": badges, "profile": profile,
		"community_inbox": inbox, "community_notifications": notifications})
	return nil
}

type earnedBadge struct {
	ID          string `json:"id"`
	Title       string `json:"title"`
	Description string `json:"description"`
	Icon        string `json:"icon"`
	Count       int64  `json:"count"`
	Unlocked    bool   `json:"unlocked"`
}

func readBadgeCatalog(ctx context.Context, db dbQuery, uid int64) ([]earnedBadge, error) {
	var found, named, votes int64
	if err := db.QueryRow(ctx, `SELECT COUNT(*) FILTER(WHERE f.user_id=$1 AND t.result='new'),
        COUNT(*) FILTER(WHERE t.named_by=$1)
        FROM community_topics t JOIN sightings s ON s.id=t.sighting_id
        JOIN frames f ON f.id=s.frame_id WHERE s.status='confirmed' AND s.cat_id=t.cat_id`, uid).Scan(&found, &named); err != nil {
		return nil, err
	}
	if err := db.QueryRow(ctx, `SELECT COUNT(*) FROM community_votes v JOIN community_topics t ON t.sighting_id=v.sighting_id
        WHERE v.user_id=$1 AND t.result IS NOT NULL AND v.choice=t.result AND v.choice!='unclear'`, uid).Scan(&votes); err != nil {
		return nil, err
	}
	return []earnedBadge{
		{"finder", "校园寻猫员", "首发并确认了校园新猫", "pin", found, found > 0},
		{"namer", "猫名题签", "为新猫定下图鉴名字", "book", named, named > 0},
		{"witness", "花纹见证人", "参与了形成身份结论的辨认投票", "focus", votes, votes > 0},
	}, nil
}

func unlockedBadges(badges []earnedBadge) []earnedBadge {
	unlocked := []earnedBadge{}
	for _, badge := range badges {
		if badge.Unlocked {
			unlocked = append(unlocked, badge)
		}
	}
	return unlocked
}

func readRetakeNotifications(ctx context.Context, db dbQuery, uid int64) ([]map[string]any, error) {
	rows, err := db.Query(ctx, `SELECT n.sighting_id,n.created_at,t.result FROM community_notifications n
        JOIN community_topics t ON t.sighting_id=n.sighting_id
        JOIN sightings s ON s.id=n.sighting_id JOIN frames f ON f.id=s.frame_id
        WHERE f.user_id=$1 ORDER BY n.created_at DESC,n.sighting_id DESC LIMIT 30`, uid)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	notifications := []map[string]any{}
	for rows.Next() {
		var id, created int64
		var outcome string
		if err := rows.Scan(&id, &created, &outcome); err != nil {
			return nil, err
		}
		notifications = append(notifications, retakeNotification(id, created, outcome))
	}
	return notifications, rows.Err()
}

func readReunions(ctx context.Context, db dbQuery, uid int64) ([]map[string]any, error) {
	rows, err := queryMaps(ctx, db, `WITH visit_range AS (
        SELECT s.cat_id,c.name AS cat_name,
            first_value(s.id) OVER visits AS first_id,last_value(s.id) OVER visits AS last_id,
            first_value(f.observed_at) OVER visits AS first_at,last_value(f.observed_at) OVER visits AS last_at
        FROM sightings s JOIN frames f ON f.id=s.frame_id JOIN cats c ON c.id=s.cat_id
        WHERE f.user_id=$1 AND s.status='confirmed'
        WINDOW visits AS(PARTITION BY s.cat_id ORDER BY f.observed_at,s.id ROWS BETWEEN UNBOUNDED PRECEDING AND UNBOUNDED FOLLOWING)
    ), dates AS (
        SELECT DISTINCT *,
            (last_at::timestamptz AT TIME ZONE 'Asia/Shanghai')::date -
            (first_at::timestamptz AT TIME ZONE 'Asia/Shanghai')::date AS days
        FROM visit_range
    )
    SELECT * FROM dates WHERE days>0 ORDER BY last_at DESC,first_at,first_id`, uid)
	if err != nil {
		return nil, err
	}
	for _, row := range rows {
		row["first_photo_url"] = fmt.Sprintf("/media/crop/%d.jpg", row["first_id"])
		row["last_photo_url"] = fmt.Sprintf("/media/crop/%d.jpg", row["last_id"])
		delete(row, "first_id")
		delete(row, "last_id")
	}
	return rows, nil
}

func (s *server) album(w http.ResponseWriter, r *http.Request) error {
	u, err := s.requireUser(r)
	if err != nil {
		return err
	}
	ctx := r.Context()
	tx, err := s.db.BeginTx(ctx, pgx.TxOptions{IsoLevel: pgx.RepeatableRead, AccessMode: pgx.ReadOnly})
	if err != nil {
		return err
	}
	defer tx.Rollback(context.Background())
	visits, err := queryMaps(ctx, tx, `WITH visits AS (
        SELECT s.cat_id,s.id,f.id AS frame_id,f.area,f.observed_at,
               count(*) OVER place AS encounters,min(f.observed_at) OVER place AS first_at,
               row_number() OVER (place ORDER BY f.observed_at DESC,s.id DESC) AS priority
        FROM frames f JOIN sightings s ON s.frame_id=f.id
        WHERE f.user_id=$1 AND s.status='confirmed'
        WINDOW place AS (PARTITION BY s.cat_id,f.area)
    )
    SELECT v.cat_id,c.name,v.area,v.encounters,v.first_at,v.observed_at AS last_at,
           v.id AS sighting_id,v.frame_id
    FROM visits v JOIN cats c ON c.id=v.cat_id WHERE v.priority=1
    ORDER BY v.observed_at DESC,v.id DESC`, u.ID)
	if err != nil {
		return err
	}
	var total, pending int64
	if err := tx.QueryRow(ctx, `SELECT
        (SELECT count(DISTINCT cat_id) FROM sightings WHERE cat_id IS NOT NULL),
        (SELECT count(*) FROM frames f JOIN sightings s ON s.frame_id=f.id
         WHERE f.user_id=$1 AND s.status='pending')`, u.ID).Scan(&total, &pending); err != nil {
		return err
	}
	if err := tx.Commit(ctx); err != nil {
		return err
	}
	writeJSON(w, http.StatusOK, map[string]any{"visits": visits, "campus_total": total, "pending": pending})
	return nil
}

func (s *server) encounter(w http.ResponseWriter, r *http.Request) error {
	u, err := s.requireUser(r)
	if err != nil {
		return err
	}
	id, err := pathID(r)
	if err != nil {
		return err
	}
	ctx := r.Context()
	tx, err := s.db.BeginTx(ctx, pgx.TxOptions{IsoLevel: pgx.RepeatableRead, AccessMode: pgx.ReadOnly})
	if err != nil {
		return err
	}
	defer tx.Rollback(context.Background())
	frames, err := queryMaps(ctx, tx, "SELECT area,observed_at,latitude,longitude,location_accuracy,location_json FROM frames WHERE id=$1 AND user_id=$2", id, u.ID)
	if err != nil {
		return err
	}
	if len(frames) == 0 {
		return pgx.ErrNoRows
	}
	frame := frames[0]
	putSightingLocation(frame)
	observed := frame["observed_at"]
	sightings, err := queryMaps(ctx, tx, `
        SELECT s.id,s.status,s.cat_id,c.name AS cat_name,
               (a.sighting_id IS NOT NULL OR COALESCE((s.analysis::jsonb->>'machine_linked') IN ('true','1'),FALSE))::integer AS automatic,
               CASE WHEN s.cat_id IS NOT NULL THEN (
                   SELECT count(*) FROM sightings p JOIN frames f ON f.id=p.frame_id
                   WHERE p.cat_id=s.cat_id AND f.user_id=$1 AND (f.observed_at,p.id)<=($2,s.id)
               ) END AS encounter_number
        FROM sightings s LEFT JOIN cats c ON c.id=s.cat_id
        LEFT JOIN auto_identity a ON a.sighting_id=s.id
        WHERE s.frame_id=$3 ORDER BY s.id`, u.ID, observed, id)
	if err != nil {
		return err
	}
	if err := tx.Commit(ctx); err != nil {
		return err
	}
	frame["sightings"] = sightings
	writeJSON(w, http.StatusOK, frame)
	return nil
}
