package main

import (
	"context"
	"encoding/json"
	"errors"
	"net/http"
	"strings"

	"github.com/jackc/pgx/v5"
	"golang.org/x/text/cases"
)

type mutation func(context.Context, pgx.Tx, int64, int64, map[string]any) (any, error)

func (s *server) mutate(operation mutation, reviewer, usesID bool) func(http.ResponseWriter, *http.Request) error {
	return func(w http.ResponseWriter, r *http.Request) error {
		authenticate := s.requireUser
		if reviewer {
			authenticate = s.requireReviewer
		}
		u, err := authenticate(r)
		if err != nil {
			return err
		}
		var id int64
		if usesID {
			id, err = pathID(r)
			if err != nil {
				return err
			}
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
		result, err := operation(ctx, tx, u.ID, id, body)
		if err != nil {
			return err
		}
		if err := tx.Commit(ctx); err != nil {
			return err
		}
		writeJSON(w, http.StatusOK, result)
		return nil
	}
}

func jsonID(value any) (int64, error) {
	number, valid := value.(json.Number)
	id, err := number.Int64()
	if !valid || err != nil || id <= 0 {
		return 0, problem(http.StatusBadRequest, "编号无效。")
	}
	return id, nil
}

func addAlias(ctx context.Context, tx pgx.Tx, userID, catID int64, body map[string]any) (any, error) {
	name, err := field(body, "name", 60, true)
	if err != nil {
		return nil, err
	}
	var canonical string
	if err := tx.QueryRow(ctx, "SELECT c.name FROM cats c JOIN sightings s ON s.cat_id=c.id WHERE c.id=$1 LIMIT 1",
		catID).Scan(&canonical); err != nil {
		return nil, err
	}
	fold := cases.Fold()
	if fold.String(name) == fold.String(canonical) {
		return nil, problem(http.StatusConflict, "这个名字已是档案名称。")
	}
	result, err := tx.Exec(ctx, "INSERT INTO aliases(cat_id,name,submitter) VALUES($1,$2,$3) ON CONFLICT DO NOTHING",
		catID, name, userID)
	if err != nil {
		return nil, err
	}
	if result.RowsAffected() != 1 {
		return nil, problem(http.StatusConflict, "这个别名已经提交过。")
	}
	return map[string]bool{"ok": true}, nil
}

func reviewAlias(ctx context.Context, tx pgx.Tx, actor, id int64, body map[string]any) (any, error) {
	approve, valid := body["approve"].(bool)
	if !valid {
		return nil, problem(http.StatusBadRequest, "审核选择无效。")
	}
	status := "rejected"
	if approve {
		status = "approved"
	}
	result, err := tx.Exec(ctx, "UPDATE aliases SET status=$1 WHERE id=$2 AND status='pending'", status, id)
	if err != nil {
		return nil, err
	}
	if result.RowsAffected() != 1 {
		return nil, problem(http.StatusConflict, "别名不存在或已审核。")
	}
	if err := audit(ctx, tx, actor, "alias", id, "pending", status, "别名审核"); err != nil {
		return nil, err
	}
	return map[string]bool{"ok": true}, nil
}

func suggestCat(ctx context.Context, tx pgx.Tx, actor, id int64, body map[string]any) (any, error) {
	var status string
	var frameID int64
	if err := tx.QueryRow(ctx, `SELECT s.status,s.frame_id FROM sightings s JOIN frames f ON f.id=s.frame_id
		WHERE s.id=$1 AND f.user_id=$2 FOR UPDATE OF s`, id, actor).Scan(&status, &frameID); err != nil {
		return nil, err
	}
	if status != "pending" {
		return nil, problem(http.StatusConflict, "已审核的目击不能更改候选。")
	}
	var catID *int64
	if value := body["cat_id"]; value != nil {
		idCandidate, err := jsonID(value)
		if err != nil {
			return nil, err
		}
		var exists, overlap bool
		if err := tx.QueryRow(ctx, `SELECT
			EXISTS(SELECT 1 FROM sightings WHERE cat_id=$1 AND status='confirmed'),
			EXISTS(SELECT 1 FROM sightings WHERE frame_id=$2 AND id!=$3 AND (cat_id=$1 OR suggested_cat_id=$1))`,
			idCandidate, frameID, id).Scan(&exists, &overlap); err != nil {
			return nil, err
		}
		if !exists {
			return nil, pgx.ErrNoRows
		}
		if overlap {
			return nil, problem(http.StatusConflict, "同框的猫不能选择同一个档案。")
		}
		catID = &idCandidate
	}
	if _, err := tx.Exec(ctx, "UPDATE sightings SET suggested_cat_id=$1 WHERE id=$2", catID, id); err != nil {
		return nil, err
	}
	return map[string]bool{"ok": true}, nil
}

func manageAreas(ctx context.Context, tx pgx.Tx, actor, _ int64, body map[string]any) (any, error) {
	action, err := field(body, "action", 12, true)
	if err != nil {
		return nil, err
	}
	name, err := field(body, "name", 60, true)
	if err != nil {
		return nil, err
	}
	name = strings.Join(strings.Fields(name), " ")
	switch action {
	case "add":
		_, err = tx.Exec(ctx, "INSERT INTO campus_areas(name) VALUES($1) ON CONFLICT DO NOTHING", name)
	case "remove":
		_, err = tx.Exec(ctx, `DELETE FROM campus_areas WHERE
			translate(name,'ABCDEFGHIJKLMNOPQRSTUVWXYZ','abcdefghijklmnopqrstuvwxyz')=
			translate($1,'ABCDEFGHIJKLMNOPQRSTUVWXYZ','abcdefghijklmnopqrstuvwxyz')`, name)
	default:
		return nil, problem(http.StatusBadRequest, "无效的区域管理操作。")
	}
	if err != nil {
		return nil, err
	}
	if err := audit(ctx, tx, actor, "campus_area", 0, nil, map[string]string{"action": action, "name": name}, "维护校园标准区域"); err != nil {
		return nil, err
	}
	return readAreas(ctx, tx)
}

func reviewBreed(ctx context.Context, tx pgx.Tx, actor, id int64, body map[string]any) (any, error) {
	breed, err := field(body, "breed", 80, false)
	if err != nil {
		return nil, err
	}
	evidence, err := field(body, "evidence", 800, breed != "")
	if err != nil {
		return nil, err
	}
	var previousBreed, previousEvidence string
	if err := tx.QueryRow(ctx, "SELECT breed,evidence FROM cats WHERE id=$1 FOR UPDATE", id).Scan(&previousBreed, &previousEvidence); err != nil {
		return nil, err
	}
	reason := evidence
	if reason == "" {
		reason = "撤回认证"
	}
	toStore := evidence
	if breed == "" {
		toStore = ""
	}
	if _, err := tx.Exec(ctx, "UPDATE cats SET breed=$1,evidence=$2 WHERE id=$3", breed, toStore, id); err != nil {
		return nil, err
	}
	if err := audit(ctx, tx, actor, "breed", id,
		map[string]string{"breed": previousBreed, "evidence": previousEvidence},
		map[string]string{"breed": breed, "evidence": evidence}, reason); err != nil {
		return nil, err
	}
	return map[string]bool{"ok": true}, nil
}

type catDetails struct {
	Name        string `json:"name"`
	Coat        string `json:"coat"`
	Sex         string `json:"sex"`
	Neutered    string `json:"neutered"`
	Care        string `json:"care_status"`
	Temperament string `json:"temperament"`
	Cover       *int64 `json:"cover_sighting_id"`
}

func readDetails(body map[string]any, defaults catDetails) (catDetails, error) {
	for _, value := range []struct {
		name     string
		dest     *string
		size     int
		required bool
	}{
		{"name", &defaults.Name, 60, true},
		{"coat", &defaults.Coat, 80, false},
		{"temperament", &defaults.Temperament, 120, false},
	} {
		if _, supplied := body[value.name]; supplied || (value.required && *value.dest == "") {
			parsed, err := field(body, value.name, value.size, value.required)
			if err != nil {
				return defaults, err
			}
			*value.dest = parsed
		}
	}
	for _, value := range []struct {
		name    string
		dest    *string
		choices []string
	}{
		{"sex", &defaults.Sex, []string{"unknown", "female", "male"}},
		{"neutered", &defaults.Neutered, []string{"unknown", "neutered", "intact"}},
		{"care_status", &defaults.Care, []string{"school", "attention", "adopted", "memorial"}},
	} {
		found := body[value.name]
		if found == nil || found == "" {
			continue
		}
		selected, valid := found.(string)
		allowed := false
		for _, option := range value.choices {
			allowed = allowed || selected == option
		}
		if !valid || !allowed {
			return defaults, problem(http.StatusBadRequest, "请检查 "+value.name+" 选项。")
		}
		*value.dest = selected
	}
	return defaults, nil
}

func updateProfile(ctx context.Context, tx pgx.Tx, actor, id int64, body map[string]any) (any, error) {
	reason, err := field(body, "reason", 400, false)
	if err != nil {
		return nil, err
	}
	if reason == "" {
		reason = "更新档案信息"
	}
	var before catDetails
	if err := tx.QueryRow(ctx, `SELECT name,coat,sex,neutered,care_status,temperament,cover_sighting_id FROM cats
		WHERE id=$1 FOR UPDATE`, id).Scan(&before.Name, &before.Coat, &before.Sex, &before.Neutered, &before.Care, &before.Temperament, &before.Cover); err != nil {
		return nil, err
	}
	after, err := readDetails(body, before)
	if err != nil {
		return nil, err
	}
	if supplied, valid := body["cover_sighting_id"]; valid {
		after.Cover = nil
		if supplied != nil {
			cover, err := jsonID(supplied)
			if err != nil {
				return nil, err
			}
			var ok bool
			if err := tx.QueryRow(ctx, `SELECT EXISTS(SELECT 1 FROM sightings
				WHERE id=$1 AND cat_id=$2 AND status='confirmed')`, cover, id).Scan(&ok); err != nil {
				return nil, err
			}
			if !ok {
				return nil, pgx.ErrNoRows
			}
			after.Cover = &cover
		}
	}
	if _, err := tx.Exec(ctx, `UPDATE cats SET name=$1,coat=$2,sex=$3,neutered=$4,care_status=$5,temperament=$6,
		cover_sighting_id=$7 WHERE id=$8`, after.Name, after.Coat, after.Sex, after.Neutered, after.Care, after.Temperament, after.Cover, id); err != nil {
		return nil, err
	}
	if err := audit(ctx, tx, actor, "profile", id, before, after, reason); err != nil {
		return nil, err
	}
	return map[string]any{"ok": true, "cat_id": id, "cover_sighting_id": after.Cover}, nil
}

func reviewIdentity(ctx context.Context, tx pgx.Tx, actor, id int64, body map[string]any) (any, error) {
	action, err := field(body, "action", 12, true)
	if err != nil {
		return nil, err
	}
	reason, err := field(body, "reason", 800, true)
	if err != nil {
		return nil, err
	}
	var frame int64
	var status string
	var originalCat *int64
	if err := tx.QueryRow(ctx, "SELECT frame_id,status,cat_id FROM sightings WHERE id=$1 FOR UPDATE", id).
		Scan(&frame, &status, &originalCat); err != nil {
		return nil, err
	}
	nextStatus := "confirmed"
	var nextCat *int64
	if action == "reopen" {
		if status == "pending" {
			return nil, problem(http.StatusConflict, "这条记录已经在审核队列中。")
		}
		nextStatus = "pending"
	} else {
		if status != "pending" {
			return nil, problem(http.StatusConflict, "这条记录已处理，请刷新后再查看。")
		}
		switch action {
		case "new":
			if supplied := body["catalog_revision"]; supplied != nil {
				var actual int64
				if err := tx.QueryRow(ctx, "SELECT revision FROM campus_reference_state WHERE singleton").Scan(&actual); err != nil {
					return nil, err
				}
				n, valid := supplied.(json.Number)
				parsed, err := n.Int64()
				if !valid || err != nil || parsed != actual {
					return nil, problem(http.StatusConflict, "审核期间图鉴已有变动，请刷新后再次比对再建档。")
				}
			}
			cat, err := readDetails(body, catDetails{Sex: "unknown", Neutered: "unknown", Care: "school"})
			if err != nil {
				return nil, err
			}
			var cid int64
			if err := tx.QueryRow(ctx, `INSERT INTO cats(name,coat,sex,neutered,care_status,temperament)
				VALUES($1,$2,$3,$4,$5,$6) RETURNING id`, cat.Name, cat.Coat, cat.Sex, cat.Neutered, cat.Care, cat.Temperament).Scan(&cid); err != nil {
				return nil, err
			}
			nextCat = &cid
		case "match":
			cid, err := jsonID(body["cat_id"])
			if err != nil {
				return nil, err
			}
			var conflict bool
			if err := tx.QueryRow(ctx, `SELECT EXISTS(SELECT 1 FROM sightings WHERE frame_id=$1 AND cat_id=$2)
				FROM cats WHERE id=$2`, frame, cid).Scan(&conflict); err != nil {
				return nil, err
			}
			if conflict {
				return nil, problem(http.StatusConflict, "同框的另一个标记已经关联到这只猫，请重新辨认。")
			}
			nextCat = &cid
		case "reject":
			nextStatus = "rejected"
		default:
			return nil, problem(http.StatusBadRequest, "无效的审核操作。")
		}
	}
	if _, err := tx.Exec(ctx, `UPDATE sightings SET status=$1,cat_id=$2,analysis=(analysis::jsonb-'machine_linked')::text WHERE id=$3`,
		nextStatus, nextCat, id); err != nil {
		return nil, err
	}
	if _, err := tx.Exec(ctx, `UPDATE community_topics SET state='cancelled',cat_id=NULL,result=NULL
		WHERE sighting_id=$1 AND state!='closed'`, id); err != nil {
		return nil, err
	}
	if _, err := tx.Exec(ctx, "DELETE FROM auto_identity WHERE sighting_id=$1", id); err != nil {
		return nil, err
	}
	if err := audit(ctx, tx, actor, "identity", id, []any{status, originalCat}, []any{nextStatus, nextCat}, reason); err != nil {
		return nil, err
	}
	return map[string]any{"id": id, "status": nextStatus, "cat_id": nextCat}, nil
}

func (s *server) reviewQueue(w http.ResponseWriter, r *http.Request) error {
	if _, err := s.requireReviewer(r); err != nil {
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
	var pending bool
	if err := tx.QueryRow(ctx, `SELECT EXISTS(SELECT 1 FROM sightings s WHERE s.status='pending' AND NOT EXISTS
		(SELECT 1 FROM community_topics t WHERE t.sighting_id=s.id AND t.state='poll'))`).Scan(&pending); err != nil {
		return err
	}
	aliases, err := queryMaps(ctx, tx, `SELECT a.id,a.name,c.name AS cat_name FROM aliases a JOIN cats c ON c.id=a.cat_id
		WHERE a.status='pending' ORDER BY a.id`)
	if err != nil {
		return err
	}
	var revision int64
	if err := tx.QueryRow(ctx, "SELECT revision FROM campus_reference_state WHERE singleton").Scan(&revision); err != nil {
		return err
	}
	areas, err := readAreas(ctx, tx)
	if err != nil {
		return err
	}
	if err := tx.Commit(ctx); err != nil && !errors.Is(err, pgx.ErrTxClosed) {
		return err
	}
	sightings := json.RawMessage("[]")
	if pending {
		endpoint := visionConfig()
		if err := endpoint.call(r, "review-queue", map[string]any{}, &sightings); err != nil {
			return err
		}
	}
	writeJSON(w, http.StatusOK, map[string]any{"sightings": sightings, "aliases": aliases, "catalog_revision": revision, "areas": areas})
	return nil
}

func (s *server) reviewSimilar(w http.ResponseWriter, r *http.Request) error {
	if _, err := s.requireReviewer(r); err != nil {
		return err
	}
	id, err := pathID(r)
	if err != nil {
		return err
	}
	return internalResult(w, r, "review-similar", map[string]int64{"sighting_id": id})
}
