package main

import (
	"context"
	"net/http"

	"github.com/jackc/pgx/v5"
	"golang.org/x/text/cases"
)

func mergeCats(ctx context.Context, tx pgx.Tx, actor, sourceID int64, body map[string]any) (any, error) {
	targetID, err := jsonID(body["target_id"])
	if err != nil {
		return nil, err
	}
	reason, err := field(body, "reason", 800, true)
	if err != nil {
		return nil, err
	}
	if sourceID == targetID {
		return nil, problem(http.StatusBadRequest, "不能将档案合并到自身。")
	}
	cats, err := queryMaps(ctx, tx, "SELECT * FROM cats WHERE id IN ($1,$2) ORDER BY id FOR UPDATE", sourceID, targetID)
	if err != nil {
		return nil, err
	}
	if len(cats) != 2 {
		return nil, pgx.ErrNoRows
	}
	src, dst := cats[0], cats[1]
	if src["id"] != sourceID {
		src, dst = dst, src
	}
	var conflict bool
	if err := tx.QueryRow(ctx, `SELECT EXISTS(SELECT 1 FROM sightings a JOIN sightings b ON a.frame_id=b.frame_id
		WHERE a.cat_id=$1 AND b.cat_id=$2)`, sourceID, targetID).Scan(&conflict); err != nil {
		return nil, err
	}
	if conflict {
		return nil, problem(http.StatusConflict, "两份档案在同一张同框照片中同时出现，请先退回其中一条同框目击再合并。")
	}
	if _, err := tx.Exec(ctx, `UPDATE sightings SET status='pending',cat_id=NULL WHERE cat_id=$1
		AND id IN (SELECT sighting_id FROM auto_identity)`, sourceID); err != nil {
		return nil, err
	}
	if _, err := tx.Exec(ctx, `DELETE FROM auto_identity WHERE sighting_id NOT IN
		(SELECT id FROM sightings WHERE status='confirmed')`); err != nil {
		return nil, err
	}
	if _, err := tx.Exec(ctx, `UPDATE sightings SET suggested_cat_id=NULL WHERE suggested_cat_id=$1
		AND frame_id IN (SELECT frame_id FROM sightings WHERE cat_id=$2 OR suggested_cat_id=$2)`, sourceID, targetID); err != nil {
		return nil, err
	}
	for _, update := range []string{
		"UPDATE sightings SET suggested_cat_id=$2 WHERE suggested_cat_id=$1",
		"UPDATE sightings SET cat_id=$2 WHERE cat_id=$1",
	} {
		if _, err := tx.Exec(ctx, update, sourceID, targetID); err != nil {
			return nil, err
		}
	}
	fields := make(map[string]any, 6)
	for _, field := range []string{"coat", "breed", "temperament", "sex", "neutered", "evidence"} {
		fields[field] = dst[field]
	}
	for _, key := range []string{"coat", "temperament"} {
		if fields[key] == "" {
			fields[key] = src[key]
		}
	}
	if fields["breed"] == "" {
		fields["breed"], fields["evidence"] = src["breed"], src["evidence"]
	}
	for _, key := range []string{"sex", "neutered"} {
		if fields[key] == "unknown" {
			fields[key] = src[key]
		}
	}
	cover := dst["cover_sighting_id"]
	if cover == nil && src["cover_sighting_id"] != nil {
		var available bool
		if err := tx.QueryRow(ctx, `SELECT EXISTS(SELECT 1 FROM sightings WHERE id=$1
			AND cat_id=$2 AND status='confirmed')`, src["cover_sighting_id"], targetID).Scan(&available); err != nil {
			return nil, err
		}
		if available {
			cover = src["cover_sighting_id"]
		}
	}
	if _, err := tx.Exec(ctx, `UPDATE cats SET coat=$1,breed=$2,evidence=$3,sex=$4,neutered=$5,
		temperament=$6,cover_sighting_id=$7 WHERE id=$8`, fields["coat"], fields["breed"], fields["evidence"],
		fields["sex"], fields["neutered"], fields["temperament"], cover, targetID); err != nil {
		return nil, err
	}
	aliasRows, err := queryMaps(ctx, tx, "SELECT name,submitter,status FROM aliases WHERE cat_id=$1", sourceID)
	if err != nil {
		return nil, err
	}
	fold := cases.Fold()
	canonical := fold.String(dst["name"].(string))
	for _, alias := range aliasRows {
		if fold.String(alias["name"].(string)) != canonical {
			if _, err := tx.Exec(ctx, `INSERT INTO aliases(cat_id,name,submitter,status)
				VALUES($1,$2,$3,$4) ON CONFLICT DO NOTHING`, targetID, alias["name"], alias["submitter"], alias["status"]); err != nil {
				return nil, err
			}
		}
	}
	if fold.String(src["name"].(string)) != canonical {
		if _, err := tx.Exec(ctx, `INSERT INTO aliases(cat_id,name,submitter,status)
			VALUES($1,$2,$3,'approved') ON CONFLICT DO NOTHING`, targetID, src["name"], actor); err != nil {
			return nil, err
		}
	}
	if _, err := tx.Exec(ctx, "DELETE FROM aliases WHERE cat_id=$1", sourceID); err != nil {
		return nil, err
	}
	if _, err := tx.Exec(ctx, `INSERT INTO cat_favorites(user_id,cat_id)
		SELECT user_id,$2 FROM cat_favorites WHERE cat_id=$1 ON CONFLICT DO NOTHING`, sourceID, targetID); err != nil {
		return nil, err
	}
	if _, err := tx.Exec(ctx, "DELETE FROM cats WHERE id=$1", sourceID); err != nil {
		return nil, err
	}
	if err := audit(ctx, tx, actor, "identity", targetID, map[string]any{"merged_from": src},
		map[string]int64{"target_id": targetID}, reason); err != nil {
		return nil, err
	}
	return map[string]any{"ok": true, "target_id": targetID}, nil
}
