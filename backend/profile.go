package main

import (
	"bytes"
	"context"
	"crypto/rand"
	"encoding/base64"
	"encoding/hex"
	"errors"
	"image"
	"image/jpeg"
	_ "image/png"
	"net/http"
	"regexp"
	"strings"
	"unicode"

	"github.com/jackc/pgx/v5"
)

const avatarLimit = 4 * 1024 * 1024

var avatarPresetPattern = regexp.MustCompile(`^avatar-(0[1-9]|1[0-8])$`)
var profileSharePattern = regexp.MustCompile(`^[a-f0-9]{32}$`)

type userProfile struct {
	Bio          string  `json:"bio"`
	AvatarPreset *string `json:"avatar_preset"`
	AvatarURL    *string `json:"avatar_url"`
	ShareToken   *string `json:"share_token"`
}

func profileID() string {
	var value [16]byte
	rand.Read(value[:])
	return hex.EncodeToString(value[:])
}

func readUserProfile(ctx context.Context, db dbQuery, uid int64) (userProfile, error) {
	var profile userProfile
	var version *string
	err := db.QueryRow(ctx, `SELECT bio,share_token,avatar_preset,avatar_version FROM user_profiles WHERE user_id=$1`, uid).
		Scan(&profile.Bio, &profile.ShareToken, &profile.AvatarPreset, &version)
	if version != nil {
		url := "/api/me/avatar?v=" + *version
		profile.AvatarURL = &url
	}
	if errors.Is(err, pgx.ErrNoRows) {
		return profile, nil
	}
	return profile, err
}

func (s *server) profileUpdate(r *http.Request, u *user, apply func(pgx.Tx) error) (userProfile, error) {
	ctx := r.Context()
	var profile userProfile
	tx, err := writeTx(ctx, s.db)
	if err != nil {
		return profile, err
	}
	defer tx.Rollback(context.Background())
	var currentID int64
	err = tx.QueryRow(ctx, `SELECT user_id FROM sessions WHERE token=$1 AND user_id=$2 AND expires>`+epochSeconds,
		digest(sessionToken(r)), u.ID).Scan(&currentID)
	if errors.Is(err, pgx.ErrNoRows) {
		return profile, problem(http.StatusUnauthorized, "请先登录。")
	}
	if err != nil {
		return profile, err
	}
	if _, err := tx.Exec(ctx, `INSERT INTO user_profiles(user_id) VALUES($1) ON CONFLICT DO NOTHING`, u.ID); err != nil {
		return profile, err
	}
	if err := apply(tx); err != nil {
		return profile, err
	}
	profile, err = readUserProfile(ctx, tx, u.ID)
	if err != nil {
		return profile, err
	}
	return profile, tx.Commit(ctx)
}

func (s *server) updateUserProfile(w http.ResponseWriter, r *http.Request) error {
	u, err := s.requireUser(r)
	if err != nil {
		return err
	}
	var body map[string]any
	if err := readJSON(w, r, 8192, &body); err != nil {
		return err
	}
	_, hasBio := body["bio"]
	share, hasShare := body["share"]
	if !hasBio && !hasShare {
		return problem(http.StatusBadRequest, "请选择要修改的资料。")
	}
	bio, err := field(body, "bio", 80, false)
	if err != nil {
		return err
	}
	if strings.ContainsFunc(bio, unicode.IsControl) {
		return problem(http.StatusBadRequest, "请输入有效的简介。")
	}
	var shareToken *string
	if hasShare {
		enabled, valid := share.(bool)
		if !valid {
			return problem(http.StatusBadRequest, "请选择是否分享主页。")
		}
		if enabled {
			value := profileID()
			shareToken = &value
		}
	}
	profile, err := s.profileUpdate(r, u, func(tx pgx.Tx) error {
		_, err := tx.Exec(r.Context(), `UPDATE user_profiles SET
			bio=CASE WHEN $2::boolean THEN $3 ELSE bio END,
			share_token=CASE WHEN NOT $4::boolean THEN share_token
				WHEN $5::text IS NULL THEN NULL ELSE COALESCE(share_token,$5) END
			WHERE user_id=$1`, u.ID, hasBio, bio, hasShare, shareToken)
		return err
	})
	if err != nil {
		return err
	}
	writeJSON(w, http.StatusOK, map[string]any{"profile": profile})
	return nil
}

func normalizeAvatar(value string) ([]byte, error) {
	prefix, encoded, ok := strings.Cut(value, ",")
	const jpegPrefix = "data:image/jpeg;base64"
	const pngPrefix = "data:image/png;base64"
	if !ok || (prefix != jpegPrefix && prefix != pngPrefix) ||
		len(encoded) > base64.StdEncoding.EncodedLen(avatarLimit) {
		return nil, problem(http.StatusBadRequest, "请选择不超过 4 MB 的 JPEG 或 PNG 图片。")
	}
	data, err := base64.StdEncoding.Strict().DecodeString(encoded)
	if err != nil || len(data) > avatarLimit {
		return nil, problem(http.StatusBadRequest, "图片数据无效或超出大小限制。")
	}
	info, format, err := image.DecodeConfig(bytes.NewReader(data))
	if err != nil || (format != "jpeg" && format != "png") ||
		(format == "jpeg" && prefix != jpegPrefix) || (format == "png" && prefix != pngPrefix) ||
		info.Width < 1 || info.Height < 1 || int64(info.Width)*int64(info.Height) > 16_000_000 {
		return nil, problem(http.StatusBadRequest, "图片格式或尺寸无效。")
	}
	original, _, err := image.Decode(bytes.NewReader(data))
	if err != nil {
		return nil, problem(http.StatusBadRequest, "图片无法读取。")
	}
	const size = 256
	square := image.NewRGBA(image.Rect(0, 0, size, size))
	bounds := original.Bounds()
	side := min(bounds.Dx(), bounds.Dy())
	offsetX := bounds.Min.X + (bounds.Dx()-side)/2
	offsetY := bounds.Min.Y + (bounds.Dy()-side)/2
	for y := range size {
		for x := range size {
			square.Set(x, y, original.At(offsetX+(2*x+1)*side/(2*size), offsetY+(2*y+1)*side/(2*size)))
		}
	}
	var buffer bytes.Buffer
	if err := jpeg.Encode(&buffer, square, &jpeg.Options{Quality: 86}); err != nil {
		return nil, err
	}
	return buffer.Bytes(), nil
}

func (s *server) updateUserAvatar(w http.ResponseWriter, r *http.Request) error {
	u, err := s.requireUser(r)
	if err != nil {
		return err
	}
	var body map[string]any
	if err := readJSON(w, r, 6*1024*1024, &body); err != nil {
		return err
	}
	var preset, version *string
	var data []byte
	if len(body) != 1 {
		return problem(http.StatusBadRequest, "请选择一种头像操作。")
	}
	if value, ok := body["preset"].(string); ok && avatarPresetPattern.MatchString(value) {
		preset = &value
	} else if value, ok := body["image"].(string); ok {
		data, err = normalizeAvatar(value)
		if err != nil {
			return err
		}
		id := profileID()
		version = &id
	} else if body["remove"] != true {
		return problem(http.StatusBadRequest, "请选择有效的头像。")
	}
	profile, err := s.profileUpdate(r, u, func(tx pgx.Tx) error {
		_, err := tx.Exec(r.Context(), `UPDATE user_profiles SET avatar_preset=$2,avatar_image=$3,avatar_version=$4 WHERE user_id=$1`,
			u.ID, preset, data, version)
		return err
	})
	if err != nil {
		return err
	}
	writeJSON(w, http.StatusOK, map[string]any{"profile": profile})
	return nil
}

func (s *server) userAvatar(w http.ResponseWriter, r *http.Request) error {
	u, err := s.requireUser(r)
	if err != nil {
		return err
	}
	var data []byte
	err = s.db.QueryRow(r.Context(), `SELECT avatar_image FROM user_profiles
		WHERE user_id=$1 AND avatar_image IS NOT NULL`, u.ID).Scan(&data)
	if err != nil {
		return err
	}
	writeAvatar(w, data)
	return nil
}

func writeAvatar(w http.ResponseWriter, data []byte) {
	w.Header().Set("Content-Type", "image/jpeg")
	w.Header().Set("Cache-Control", "private, no-store")
	_, _ = w.Write(data)
}

func (s *server) sharedUserProfile(w http.ResponseWriter, r *http.Request) error {
	if _, err := s.requireUser(r); err != nil {
		return err
	}
	token := r.PathValue("token")
	if !profileSharePattern.MatchString(token) {
		return problem(http.StatusNotFound, "主页不存在或已停止分享。")
	}
	ctx := r.Context()
	tx, err := s.db.BeginTx(ctx, pgx.TxOptions{IsoLevel: pgx.RepeatableRead, AccessMode: pgx.ReadOnly})
	if err != nil {
		return err
	}
	defer tx.Rollback(context.Background())
	var uid int64
	var bio, nickname string
	var avatarURL *string
	var preset, version *string
	err = tx.QueryRow(ctx, `SELECT p.user_id,u.nickname,p.bio,p.avatar_preset,p.avatar_version
		FROM user_profiles p JOIN users u ON u.id=p.user_id WHERE p.share_token=$1`, token).
		Scan(&uid, &nickname, &bio, &preset, &version)
	if err != nil {
		return err
	}
	badges, err := readBadgeCatalog(ctx, tx, uid)
	if err != nil {
		return err
	}
	if err := tx.Commit(ctx); err != nil {
		return err
	}
	if version != nil {
		url := "/api/profiles/" + token + "/avatar?v=" + *version
		avatarURL = &url
	}
	writeJSON(w, http.StatusOK, map[string]any{
		"profile": map[string]any{"nickname": nickname, "bio": bio, "avatar_preset": preset, "avatar_url": avatarURL},
		"badges":  unlockedBadges(badges),
	})
	return nil
}

func (s *server) sharedUserAvatar(w http.ResponseWriter, r *http.Request) error {
	if _, err := s.requireUser(r); err != nil {
		return err
	}
	token := r.PathValue("token")
	if !profileSharePattern.MatchString(token) {
		return problem(http.StatusNotFound, "主页不存在或已停止分享。")
	}
	var data []byte
	err := s.db.QueryRow(r.Context(), `SELECT avatar_image FROM user_profiles
		WHERE share_token=$1 AND avatar_image IS NOT NULL`, token).Scan(&data)
	if err != nil {
		return err
	}
	writeAvatar(w, data)
	return nil
}
