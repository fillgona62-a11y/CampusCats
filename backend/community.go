package main

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"strconv"
	"strings"
	"time"
	"unicode"

	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgconn"
)

var retakeReasons = map[string]string{
	"tie":         "投票截止时，得票最高的选项票数相同。",
	"no_votes":    "投票截止时，还没有收到投票。",
	"unclear":     "投票结果认为这张照片的辨认证据不足。",
	"unavailable": "投票选中的档案已变更，或同框已有一条记录关联该档案。",
}

func (s *server) closeDue(ctx context.Context) error {
	// Most browse requests do not have a due poll.
	var due bool
	err := s.db.QueryRow(ctx, "SELECT EXISTS(SELECT 1 FROM community_topics WHERE state='poll' AND closes<="+epochSeconds+")").Scan(&due)
	if err != nil || !due {
		return err
	}
	for {
		settled, err := s.settleBatch(ctx)
		if err != nil || settled < 32 {
			return err
		}
	}
}

type dueTopic struct {
	id, owner, frame int64
}

func (s *server) settleBatch(ctx context.Context) (int, error) {
	tx, err := writeTx(ctx, s.db)
	if err != nil {
		return 0, err
	}
	defer tx.Rollback(context.Background())
	rows, err := tx.Query(ctx, `
        SELECT t.sighting_id,f.user_id,s.frame_id FROM community_topics t
        JOIN sightings s ON s.id=t.sighting_id JOIN frames f ON f.id=s.frame_id
        WHERE t.state='poll' AND t.closes<=`+epochSeconds+`
        ORDER BY t.closes,t.sighting_id LIMIT 32 FOR UPDATE OF t`)
	if err != nil {
		return 0, err
	}
	topics, err := pgx.CollectRows(rows, func(row pgx.CollectableRow) (dueTopic, error) {
		var topic dueTopic
		err := row.Scan(&topic.id, &topic.owner, &topic.frame)
		return topic, err
	})
	if err != nil {
		return 0, err
	}
	var now int64
	if err := tx.QueryRow(ctx, "SELECT "+epochSeconds).Scan(&now); err != nil {
		return 0, err
	}
	for _, topic := range topics {
		if err := settleTopic(ctx, tx, topic, now); err != nil {
			return 0, err
		}
	}
	return len(topics), tx.Commit(ctx)
}

func settleTopic(ctx context.Context, tx pgx.Tx, topic dueTopic, now int64) error {
	rows, err := tx.Query(ctx, "SELECT choice,COUNT(*) FROM community_votes WHERE sighting_id=$1 GROUP BY choice ORDER BY COUNT(*) DESC LIMIT 2", topic.id)
	if err != nil {
		return err
	}
	type tally struct {
		choice string
		count  int64
	}
	scores, err := pgx.CollectRows(rows, func(row pgx.CollectableRow) (tally, error) {
		var score tally
		err := row.Scan(&score.choice, &score.count)
		return score, err
	})
	if err != nil {
		return err
	}
	outcome := "no_votes"
	if len(scores) > 0 {
		outcome = scores[0].choice
		if len(scores) == 2 && scores[0].count == scores[1].count {
			outcome = "tie"
		}
	}
	if outcome == "new" {
		return settleNewCat(ctx, tx, topic)
	}
	var catID *int64
	if candidate, err := strconv.ParseInt(outcome, 10, 64); err == nil {
		var available bool
		if err := tx.QueryRow(ctx, `SELECT
            EXISTS(SELECT 1 FROM sightings WHERE cat_id=$1 AND status='confirmed')
            AND NOT EXISTS(SELECT 1 FROM sightings WHERE frame_id=$2 AND cat_id=$1)`, candidate, topic.frame).Scan(&available); err != nil {
			return err
		}
		if available {
			catID = &candidate
			if _, err := tx.Exec(ctx, "UPDATE sightings SET status='confirmed',cat_id=$1,suggested_cat_id=$1 WHERE id=$2", candidate, topic.id); err != nil {
				return err
			}
			if err := audit(ctx, tx, topic.owner, "identity", topic.id, []any{"pending", nil}, []any{"confirmed", candidate}, "社区投票确认已有档案"); err != nil {
				return err
			}
		} else {
			outcome = "unavailable"
		}
	}
	if _, err := tx.Exec(ctx, "UPDATE community_topics SET state='closed',cat_id=$1,result=$2 WHERE sighting_id=$3", catID, outcome, topic.id); err != nil {
		return err
	}
	if catID != nil {
		return nil
	}
	if _, err := tx.Exec(ctx, "UPDATE sightings SET status='rejected',cat_id=NULL WHERE id=$1", topic.id); err != nil {
		return err
	}
	if _, err := tx.Exec(ctx, "INSERT INTO community_notifications(sighting_id,created_at) VALUES($1,$2)", topic.id, now); err != nil {
		return err
	}
	return audit(ctx, tx, topic.owner, "identity", topic.id, []any{"pending", nil}, []any{"rejected", nil}, retakeReasons[outcome])
}

func settleNewCat(ctx context.Context, tx pgx.Tx, topic dueTopic) error {
	var id int64
	err := tx.QueryRow(ctx, `INSERT INTO cats(name,coat)
        SELECT $1,left(coalesce(analysis::jsonb->>'coat_hint',''),80)
        FROM sightings WHERE id=$2 RETURNING id`, fmt.Sprintf("待命名猫 #%d", topic.id), topic.id).Scan(&id)
	if err != nil {
		return err
	}
	if _, err := tx.Exec(ctx, "UPDATE sightings SET status='confirmed',cat_id=$1 WHERE id=$2", id, topic.id); err != nil {
		return err
	}
	if _, err := tx.Exec(ctx, "UPDATE community_topics SET state='public_name',cat_id=$1,result='new' WHERE sighting_id=$2", id, topic.id); err != nil {
		return err
	}
	return audit(ctx, tx, topic.owner, "identity", topic.id, []any{"pending", nil}, []any{"confirmed", id}, "社区投票判定为新猫")
}

func (s *server) vote(w http.ResponseWriter, r *http.Request) error {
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
	choice, ok := body["choice"].(string)
	if !ok || choice == "" {
		return problem(http.StatusBadRequest, "投票选项无效。")
	}
	ctx := r.Context()
	if err := s.closeDue(ctx); err != nil {
		return err
	}
	tx, err := writeTx(ctx, s.db)
	if err != nil {
		return err
	}
	defer tx.Rollback(context.Background())
	var state string
	var deadline *int64
	if err := tx.QueryRow(ctx, "SELECT state,closes FROM community_topics WHERE sighting_id=$1 FOR UPDATE", id).Scan(&state, &deadline); err != nil {
		return err
	}
	var now int64
	if err := tx.QueryRow(ctx, "SELECT "+epochSeconds).Scan(&now); err != nil {
		return err
	}
	if state != "poll" || deadline == nil || now >= *deadline {
		return problem(http.StatusConflict, "投票已截止。")
	}

	var option bool
	if err := tx.QueryRow(ctx, "SELECT EXISTS(SELECT 1 FROM community_options WHERE sighting_id=$1 AND choice=$2)", id, choice).Scan(&option); err != nil {
		return err
	}
	if !option {
		return problem(http.StatusBadRequest, "投票选项无效。")
	}
	if choice != "new" && choice != "unclear" {
		candidate, err := strconv.ParseInt(choice, 10, 64)
		if err != nil {
			return problem(http.StatusBadRequest, "投票选项无效。")
		}
		var active bool
		if err := tx.QueryRow(ctx, "SELECT EXISTS(SELECT 1 FROM sightings WHERE cat_id=$1 AND status='confirmed')", candidate).Scan(&active); err != nil {
			return err
		}
		if !active {
			return problem(http.StatusBadRequest, "投票选项无效。")
		}
	}
	changed, err := tx.Exec(ctx, `INSERT INTO community_votes(sighting_id,user_id,choice) VALUES($1,$2,$3)
        ON CONFLICT(sighting_id,user_id) DO NOTHING`, id, u.ID, choice)
	if err != nil {
		var pg *pgconn.PgError
		if errors.As(err, &pg) && pg.ConstraintName == "campus_vote_open" {
			return problem(http.StatusConflict, "投票已截止。")
		}
		return err
	}
	if changed.RowsAffected() != 1 {
		return problem(http.StatusConflict, "这个账号已经为本条目击投过票。")
	}
	if err := tx.Commit(ctx); err != nil {
		return err
	}
	writeJSON(w, http.StatusOK, map[string]bool{"ok": true})
	return nil
}

func (s *server) name(w http.ResponseWriter, r *http.Request) error {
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
	name, err := field(body, "name", 40, true)
	if err != nil {
		return err
	}
	for _, c := range name {
		if c != ' ' && (!unicode.IsGraphic(c) || unicode.IsSpace(c)) {
			return problem(http.StatusBadRequest, "猫名含不可见字符。")
		}
	}
	ctx := r.Context()
	if err := s.closeDue(ctx); err != nil {
		return err
	}
	tx, err := writeTx(ctx, s.db)
	if err != nil {
		return err
	}
	defer tx.Rollback(context.Background())
	var state string
	var cat, owner int64
	if err := tx.QueryRow(ctx, `SELECT t.state,t.cat_id,f.user_id FROM community_topics t
        JOIN sightings s ON s.id=t.sighting_id AND s.cat_id=t.cat_id JOIN frames f ON f.id=s.frame_id
        WHERE t.sighting_id=$1 FOR UPDATE OF t`, id).Scan(&state, &cat, &owner); err != nil {
		return err
	}
	if state != "private_name" && state != "public_name" {
		return problem(http.StatusConflict, "命名已经结束。")
	}
	if state == "private_name" && owner != u.ID {
		return problem(http.StatusForbidden, "命名权属于首位提交该目击的账号。")
	}
	if _, err := tx.Exec(ctx, "UPDATE cats SET name=$1 WHERE id=$2", name, cat); err != nil {
		return err
	}
	if _, err := tx.Exec(ctx, "UPDATE community_topics SET state='named',named_by=$1 WHERE sighting_id=$2", u.ID, id); err != nil {
		return err
	}
	if err := audit(ctx, tx, u.ID, "cat_name", cat, nil, name, "校园猫命名"); err != nil {
		return err
	}
	if err := tx.Commit(ctx); err != nil {
		return err
	}
	writeJSON(w, http.StatusOK, map[string]any{"cat_id": cat, "name": name})
	return nil
}

type topicView struct {
	ID           int64           `json:"id"`
	State        string          `json:"state"`
	Area         string          `json:"area"`
	CatID        *int64          `json:"cat_id"`
	Name         *string         `json:"name"`
	Closes       *int64          `json:"closes"`
	Result       *string         `json:"result"`
	Voted        *string         `json:"voted"`
	Options      []pollOption    `json:"options"`
	Distribution json.RawMessage `json:"distribution"`
	Calibrated   bool            `json:"calibrated"`
}

type pollOption struct {
	Key       string `json:"key"`
	Label     string `json:"label"`
	Votes     *int64 `json:"votes"`
	PhotoID   *int64 `json:"photo_id"`
	Available bool   `json:"available"`
}

func (s *server) community(w http.ResponseWriter, r *http.Request) error {
	u, err := s.requireUser(r)
	if err != nil {
		return err
	}
	page := 0
	if raw := r.PathValue("page"); raw != "" {
		page, err = strconv.Atoi(raw)
		if err != nil || page < 0 || len(raw) > 5 {
			return problem(http.StatusNotFound, "接口不存在。")
		}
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
	rows, err := tx.Query(ctx, `
        SELECT t.sighting_id,t.state,f.area,t.cat_id,c.name,t.closes,t.result,v.choice,t.options,t.distribution,t.calibrated
        FROM community_topics t JOIN sightings s ON s.id=t.sighting_id JOIN frames f ON f.id=s.frame_id
        LEFT JOIN cats c ON c.id=t.cat_id
        LEFT JOIN community_votes v ON v.sighting_id=t.sighting_id AND v.user_id=$1
        WHERE t.state!='private_name' OR f.user_id=$1
        ORDER BY CASE t.state WHEN 'private_name' THEN 0 WHEN 'public_name' THEN 1 WHEN 'poll' THEN 2 ELSE 3 END,
                 t.sighting_id DESC LIMIT 21 OFFSET $2`, u.ID, page*20)
	if err != nil {
		return err
	}
	type topicData struct {
		topicView
		options string
	}
	found, err := pgx.CollectRows(rows, func(row pgx.CollectableRow) (topicData, error) {
		var item topicData
		var calibrated int
		var distribution string
		err := row.Scan(&item.ID, &item.State, &item.Area, &item.CatID, &item.Name, &item.Closes, &item.Result,
			&item.Voted, &item.options, &distribution, &calibrated)
		item.Distribution = json.RawMessage(distribution)
		item.Calibrated = calibrated == 1
		return item, err
	})
	if err != nil {
		return err
	}
	output := make([]topicView, 0, min(20, len(found)))
	for _, item := range found[:min(20, len(found))] {
		keys := []string{}
		if item.Closes != nil {
			if err := json.Unmarshal([]byte(item.options), &keys); err != nil {
				return err
			}
			keys = append(keys, "new", "unclear")
		} else {
			decoder := json.NewDecoder(strings.NewReader(string(item.Distribution)))
			if _, err := decoder.Token(); err != nil {
				return err
			}
			for decoder.More() {
				key, err := decoder.Token()
				if err != nil {
					return err
				}
				keys = append(keys, key.(string))
				var score json.RawMessage
				if err := decoder.Decode(&score); err != nil {
					return err
				}
			}
		}
		item.Options = make([]pollOption, 0, len(keys))
		for _, key := range keys {
			option, err := readPollOption(ctx, tx, item.topicView, key)
			if err != nil {
				return err
			}
			item.Options = append(item.Options, option)
		}
		output = append(output, item.topicView)
	}
	if err := tx.Commit(ctx); err != nil {
		return err
	}
	writeJSON(w, http.StatusOK, map[string]any{"topics": output, "more": len(found) > 20})
	return nil
}

func readPollOption(ctx context.Context, tx pgx.Tx, topic topicView, key string) (pollOption, error) {
	option := pollOption{Key: key, Available: true}
	switch key {
	case "new":
		option.Label = "确认是新猫"
	case "unclear":
		option.Label = "照片证据不足"
	default:
		option.Label = "档案已变更"
		option.Available = false
		if id, err := strconv.ParseInt(key, 10, 64); err == nil {
			err = tx.QueryRow(ctx, `SELECT c.name,MAX(s.id) FROM cats c JOIN sightings s ON s.cat_id=c.id
                WHERE c.id=$1 AND s.status='confirmed' GROUP BY c.id`, id).Scan(&option.Label, &option.PhotoID)
			if err == nil {
				option.Available = true
			} else if !errors.Is(err, pgx.ErrNoRows) {
				return option, err
			}
		}
	}
	if topic.State != "poll" {
		var votes int64
		if err := tx.QueryRow(ctx, "SELECT count(*) FROM community_votes WHERE sighting_id=$1 AND choice=$2", topic.ID, key).Scan(&votes); err != nil {
			return option, err
		}
		option.Votes = &votes
	}
	return option, nil
}

func readInbox(ctx context.Context, db interface {
	QueryRow(context.Context, string, ...any) pgx.Row
}, uid int64) (int64, error) {
	var count int64
	err := db.QueryRow(ctx, `
        SELECT count(*) FROM community_topics t JOIN sightings s ON s.id=t.sighting_id JOIN frames f ON f.id=s.frame_id
        WHERE (s.cat_id=t.cat_id AND (t.state='public_name' OR (t.state='private_name' AND f.user_id=$1)))
        OR (s.status='pending' AND t.state='poll' AND t.closes>`+epochSeconds+` AND NOT EXISTS
            (SELECT 1 FROM community_votes v WHERE v.sighting_id=t.sighting_id AND v.user_id=$1))`, uid).Scan(&count)
	return count, err
}

func (s *server) pruneExpiredAuth(ctx context.Context) error {
	tx, err := writeTx(ctx, s.db)
	if err != nil {
		return err
	}
	defer tx.Rollback(context.Background())
	if _, err := tx.Exec(ctx, "DELETE FROM sessions WHERE expires<="+epochSeconds); err != nil {
		return err
	}
	if _, err := tx.Exec(ctx, "DELETE FROM throttle WHERE expires<="+epochSeconds); err != nil {
		return err
	}
	return tx.Commit(ctx)
}

func retakeNotification(id, created int64, result string) map[string]any {
	return map[string]any{
		"id": id, "sighting_id": id, "title": "请重新拍摄这次目击",
		"message": retakeReasons[result] + "本次目击未收录。请重拍，并尽量拍清猫的脸部或侧身花纹。",
		"created": isoUTC(time.Unix(created, 0)),
	}
}
