package main

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"math"
	"net/http"
	"os"
	"path/filepath"
	"strconv"
	"time"

	"github.com/jackc/pgx/v5"
)

func (s *server) limitPhoto(r *http.Request, user *user, upload bool) error {
	var bucket string
	switch {
	case upload:
		bucket = "photo:" + strconv.FormatInt(user.ID, 10)
	case user != nil:
		bucket = "photo:user:" + strconv.FormatInt(user.ID, 10)
	default:
		bucket = "photo:guest:" + s.clientIP(r)
	}
	return s.throttle(r.Context(), bucket, 180, time.Hour)
}

type photoPreparation struct {
	PreviousFrameID int64             `json:"previous_frame_id"`
	Image           string            `json:"image"`
	DuplicateImage  bool              `json:"duplicate_image"`
	Revision        int64             `json:"revision"`
	Targets         []photoTarget     `json:"targets"`
	Media           map[string][]byte `json:"media"`
	Metadata        struct {
		RequestID   string   `json:"request_id"`
		RequestHash string   `json:"request_hash"`
		Area        string   `json:"area"`
		Note        string   `json:"note"`
		Observed    string   `json:"observed_at"`
		Latitude    *float64 `json:"latitude"`
		Longitude   *float64 `json:"longitude"`
		Accuracy    *float64 `json:"location_accuracy"`
		Suggestions []*int64 `json:"suggestions"`
	} `json:"metadata"`
}

type photoTarget struct {
	Box      json.RawMessage            `json:"box"`
	Crop     string                     `json:"crop"`
	Thumb    string                     `json:"thumb"`
	Analysis map[string]json.RawMessage `json:"analysis"`
	Decision struct {
		Estimate struct {
			Calibrated bool `json:"calibrated"`
			Choices    []struct {
				Key    string  `json:"key"`
				Name   string  `json:"name"`
				Weight float64 `json:"weight"`
			} `json:"choices"`
		} `json:"identity_estimate"`
		Profile struct {
			Coat string `json:"coat"`
		} `json:"ai_profile"`
	} `json:"decision"`
}

func (s *server) upload(w http.ResponseWriter, r *http.Request) error {
	endpoint, enabled := visionConfig()
	if !enabled {
		s.compat.ServeHTTP(w, r)
		return nil
	}
	account, err := s.requireUser(r)
	if err != nil {
		return err
	}
	// The old client has a distinct recognition flow and request fingerprint.
	original, err := io.ReadAll(http.MaxBytesReader(w, r.Body, photoRequestLimit))
	if err != nil {
		var tooLarge *http.MaxBytesError
		if errors.As(err, &tooLarge) {
			return problem(413, "请求为空或超过大小限制。")
		}
		return problem(400, "请求内容无法解析。")
	}
	r.Body = io.NopCloser(bytes.NewReader(original))
	var body map[string]json.RawMessage
	if err := readJSON(w, r, photoRequestLimit, &body); err != nil {
		return err
	}
	if body == nil {
		return problem(400, "请求格式无效。")
	}
	if _, hasConsent := body["cloud_photo"]; !hasConsent {
		r.Body = io.NopCloser(bytes.NewReader(original))
		s.compat.ServeHTTP(w, r)
		return nil
	}
	if err := s.limitPhoto(r, account, true); err != nil {
		return err
	}
	body["_user_id"], _ = json.Marshal(account.ID)
	var prepared photoPreparation
	if err := endpoint.call(r, "prepare", body, &prepared); err != nil {
		return err
	}
	frame := prepared.PreviousFrameID
	if frame == 0 {
		frame, err = s.persistFrame(r.Context(), account.ID, &prepared)
		if err != nil {
			return err
		}
	}
	var receipt json.RawMessage
	payload := map[string]int64{"frame_id": frame, "_user_id": account.ID}
	if err := endpoint.call(r, "receipt", payload, &receipt); err != nil {
		return err
	}
	writeJSON(w, 200, receipt)
	return nil
}

func (s *server) persistFrame(ctx context.Context, uid int64, photo *photoPreparation) (int64, error) {
	tx, err := writeTx(ctx, s.db)
	if err != nil {
		return 0, err
	}
	defer tx.Rollback(ctx)
	m := photo.Metadata
	var frame int64
	var hash string
	err = tx.QueryRow(ctx, `SELECT id,request_hash FROM frames WHERE user_id=$1 AND request_id=$2`, uid, m.RequestID).Scan(&frame, &hash)
	if err == nil {
		if hash != m.RequestHash {
			return 0, problem(409, "此提交编号已被其他内容使用，请重新提交。")
		}
		return frame, nil
	}
	if !errors.Is(err, pgx.ErrNoRows) {
		return 0, err
	}
	var duplicate bool
	if err := tx.QueryRow(ctx, `SELECT EXISTS(SELECT 1 FROM frames WHERE image=$1)`, photo.Image).Scan(&duplicate); err != nil {
		return 0, err
	}
	if duplicate || photo.DuplicateImage {
		return 0, problem(409, "这张相同的照片已提交过，请使用本次目击的新照片。")
	}
	if len(photo.Targets) < 1 || len(photo.Targets) != len(m.Suggestions) || len(photo.Media[photo.Image]) == 0 {
		return 0, errors.New("incomplete vision preparation")
	}
	for index, target := range photo.Targets {
		if target.Analysis == nil || len(photo.Media[target.Crop]) == 0 || len(photo.Media[target.Thumb]) == 0 {
			return 0, errors.New("incomplete vision target")
		}
		if suggestion := m.Suggestions[index]; suggestion != nil {
			if err := tx.QueryRow(ctx, `SELECT EXISTS(SELECT 1 FROM sightings WHERE cat_id=$1 AND status='confirmed')`, *suggestion).Scan(&duplicate); err != nil {
				return 0, err
			}
			if !duplicate {
				return 0, problem(404, "记录不存在或已撤回。")
			}
		}
	}
	var revision int64
	if err := tx.QueryRow(ctx, `SELECT revision FROM campus_reference_state WHERE singleton`).Scan(&revision); err != nil {
		return 0, err
	}
	if err := persistPhotoFiles(s.mediaDir, photo.Media); err != nil {
		return 0, err
	}
	if m.Observed == "" {
		m.Observed = time.Now().UTC().Format("2006-01-02T15:04:05+00:00")
	}
	err = tx.QueryRow(ctx, `
		INSERT INTO frames(user_id,request_id,request_hash,image,area,note,observed_at,latitude,longitude,location_accuracy)
		VALUES($1,$2,$3,$4,$5,$6,$7,$8,$9,$10) RETURNING id
	`, uid, m.RequestID, m.RequestHash, photo.Image, m.Area, m.Note, m.Observed, m.Latitude, m.Longitude, m.Accuracy).Scan(&frame)
	if err != nil {
		return 0, err
	}
	choices := make([]string, len(photo.Targets))
	counts := make(map[string]int)
	if revision == photo.Revision {
		for index, target := range photo.Targets {
			choices[index] = target.selectedChoice()
			counts[choices[index]]++
		}
	}
	for index, target := range photo.Targets {
		choice := choices[index]
		if choice != "new" && counts[choice] != 1 {
			choice = ""
		}
		if err := saveSighting(ctx, tx, uid, frame, target, m.Suggestions[index], choice); err != nil {
			return 0, err
		}
	}
	return frame, tx.Commit(ctx)
}

func (t photoTarget) selectedChoice() string {
	choice, weight := "", 0.0
	for _, option := range t.Decision.Estimate.Choices {
		if option.Weight > weight {
			choice, weight = option.Key, option.Weight
		}
	}
	if math.RoundToEven(weight*1e12)/1e12 <= .60 {
		return ""
	}
	if choice == "new" {
		return choice
	}
	if id, err := strconv.ParseInt(choice, 10, 64); err == nil && id > 0 {
		return choice
	}
	return ""
}

func saveSighting(ctx context.Context, tx pgx.Tx, uid, frame int64, target photoTarget, suggestion *int64, choice string) error {
	decision := "poll"
	var decided *string
	distribution := make(map[string]float64)
	options := make([]string, 0, len(target.Decision.Estimate.Choices))
	for _, item := range target.Decision.Estimate.Choices {
		distribution[item.Key] = item.Weight
		if id, err := strconv.ParseInt(item.Key, 10, 64); err == nil && id > 0 {
			options = append(options, item.Key)
		}
	}
	if choice != "" {
		decision, decided = "existing", &choice
		if choice == "new" {
			decision = "new"
		} else {
			target.Analysis["machine_linked"] = json.RawMessage("true")
		}
	}
	if coat := target.Decision.Profile.Coat; coat != "" && coat != "花色待确认" && coat != "花色待补充" {
		target.Analysis["coat_hint"], _ = json.Marshal(coat)
	}
	target.Analysis["identity_estimate"], _ = json.Marshal(map[string]any{
		"decision": decision, "choice": decided, "calibrated": target.Decision.Estimate.Calibrated,
		"choices": target.Decision.Estimate.Choices,
	})
	analysis, err := json.Marshal(target.Analysis)
	if err != nil {
		return err
	}
	var sighting int64
	err = tx.QueryRow(ctx, `
		INSERT INTO sightings(frame_id,box,crop,analysis,suggested_cat_id) VALUES($1,$2,$3,$4,$5) RETURNING id
	`, frame, string(target.Box), target.Crop, string(analysis), suggestion).Scan(&sighting)
	if err != nil {
		return err
	}
	if _, err := tx.Exec(ctx, `INSERT INTO thumbnails(sighting_id,image) VALUES($1,$2)`, sighting, target.Thumb); err != nil {
		return err
	}
	calibrated := 0
	if target.Decision.Estimate.Calibrated {
		calibrated = 1
	}
	scores, _ := json.Marshal(distribution)
	switch decision {
	case "poll":
		if suggestion != nil {
			key := strconv.FormatInt(*suggestion, 10)
			if _, exists := distribution[key]; !exists {
				options = append(options, key)
			}
		}
		choices, _ := json.Marshal(options)
		_, err := tx.Exec(ctx, `
			INSERT INTO community_topics(sighting_id,state,closes,options,distribution,calibrated)
			VALUES($1,'poll',floor(extract(epoch from clock_timestamp()))::bigint+86400,$2,$3,$4)
		`, sighting, string(choices), string(scores), calibrated)
		return err
	case "new":
		var coat string
		_ = json.Unmarshal(target.Analysis["coat_hint"], &coat)
		if chars := []rune(coat); len(chars) > 80 {
			coat = string(chars[:80])
		}
		var cat int64
		if err := tx.QueryRow(ctx, `INSERT INTO cats(name,coat) VALUES($1,$2) RETURNING id`,
			fmt.Sprintf("待命名猫 #%d", sighting), coat).Scan(&cat); err != nil {
			return err
		}
		if _, err := tx.Exec(ctx, `UPDATE sightings SET status='confirmed',cat_id=$2 WHERE id=$1`, sighting, cat); err != nil {
			return err
		}
		if _, err := tx.Exec(ctx, `
			INSERT INTO community_topics(sighting_id,state,cat_id,options,distribution,calibrated,result)
			VALUES($1,'private_name',$2,'[]',$3,$4,'new')
		`, sighting, cat, string(scores), calibrated); err != nil {
			return err
		}
		return audit(ctx, tx, uid, "identity", sighting, []any{"pending", nil}, []any{"confirmed", cat}, "系统高置信判定为新猫")
	default:
		cat, _ := strconv.ParseInt(choice, 10, 64)
		if _, err := tx.Exec(ctx, `UPDATE sightings SET status='confirmed',cat_id=$2 WHERE id=$1`, sighting, cat); err != nil {
			return err
		}
		return audit(ctx, tx, uid, "identity", sighting, []any{"pending", nil}, []any{"confirmed", cat},
			fmt.Sprintf("系统联合辨认归档（估计概率 %.1f%%）", distribution[choice]*100))
	}
}

func persistPhotoFiles(directory string, blobs map[string][]byte) error {
	for name, contents := range blobs {
		sum := sha256.Sum256(contents)
		if name != hex.EncodeToString(sum[:])+".jpg" {
			return errors.New("invalid vision media checksum")
		}
		if err := persistPhotoFile(directory, name, contents); err != nil {
			return err
		}
	}
	return nil
}

func persistPhotoFile(directory, name string, contents []byte) error {
	dest := filepath.Join(directory, name)
	if _, err := os.Stat(dest); err == nil {
		return nil
	} else if !errors.Is(err, os.ErrNotExist) {
		return err
	}
	f, err := os.CreateTemp(directory, ".upload-*.tmp")
	if err != nil {
		return err
	}
	defer os.Remove(f.Name())
	defer f.Close()
	if err := f.Chmod(0640); err != nil {
		return err
	}
	if _, err := f.Write(contents); err != nil {
		return err
	}
	if err := f.Sync(); err != nil {
		return err
	}
	if err := f.Close(); err != nil {
		return err
	}
	return os.Rename(f.Name(), dest)
}
