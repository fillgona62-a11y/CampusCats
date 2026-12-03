package main

import (
	"bytes"
	"context"
	"crypto/pbkdf2"
	"crypto/rand"
	"crypto/sha256"
	"crypto/subtle"
	"encoding/base64"
	"encoding/hex"
	"errors"
	"net/http"
	"regexp"
	"strconv"
	"strings"
	"time"
	"unicode"
	"unicode/utf8"

	"github.com/jackc/pgx/v5"
)

type user struct {
	ID       int64  `json:"id"`
	Email    string `json:"email"`
	Nickname string `json:"nickname"`
	Role     string `json:"role"`
}

const sessionName = "campus_session"
const sessionSeconds = 30 * 86400

var emailPattern = regexp.MustCompile(`^[^@]+@[^@]+\.[^@]+$`)

func digest(value string) string {
	sum := sha256.Sum256([]byte(value))
	return hex.EncodeToString(sum[:])
}

func tokenValue(length int) (string, error) {
	generated := make([]byte, length)
	if _, err := rand.Read(generated); err != nil {
		return "", err
	}
	return base64.RawURLEncoding.EncodeToString(generated), nil
}

func sessionToken(r *http.Request) string {
	cookie, err := r.Cookie(sessionName)
	if err != nil {
		return ""
	}
	return cookie.Value
}

func (s *server) setSession(w http.ResponseWriter, token string) {
	maxAge := sessionSeconds
	if token == "" {
		maxAge = -1
	}
	http.SetCookie(w, &http.Cookie{
		Name: sessionName, Value: token, Path: "/", HttpOnly: true,
		SameSite: http.SameSiteLaxMode, Secure: s.secureCookie, MaxAge: maxAge,
	})
}

func (s *server) currentUser(r *http.Request) (*user, error) {
	token := sessionToken(r)
	if token == "" {
		return nil, nil
	}
	var u user
	err := s.db.QueryRow(r.Context(), "SELECT u.id,u.email,u.nickname,u.role FROM users u JOIN sessions s ON s.user_id=u.id WHERE s.token=$1 AND s.expires>"+epochSeconds,
		digest(token)).Scan(&u.ID, &u.Email, &u.Nickname, &u.Role)
	if errors.Is(err, pgx.ErrNoRows) {
		return nil, nil
	}
	if err != nil {
		return nil, err
	}
	return &u, nil
}

func (s *server) requireUser(r *http.Request) (*user, error) {
	u, err := s.currentUser(r)
	if err == nil && u == nil {
		return nil, problem(http.StatusUnauthorized, "请先登录。")
	}
	return u, err
}

func (s *server) requireReviewer(r *http.Request) (*user, error) {
	u, err := s.requireUser(r)
	if err == nil && u.Role != "reviewer" {
		return nil, problem(http.StatusForbidden, "需要审核员权限。")
	}
	return u, err
}

func (s *server) session(w http.ResponseWriter, r *http.Request) error {
	u, err := s.currentUser(r)
	if err != nil {
		return err
	}
	writeJSON(w, http.StatusOK, map[string]*user{"user": u})
	return nil
}

func (s *server) throttle(ctx context.Context, bucket string, limit int, window time.Duration) error {
	var hits int
	err := s.db.QueryRow(ctx, `
        WITH stamp AS (SELECT `+epochSeconds+` AS now)
        INSERT INTO throttle(bucket,expires,hits)
        SELECT $1,now+$2,1 FROM stamp
        ON CONFLICT(bucket) DO UPDATE SET
            hits=CASE WHEN throttle.expires<=(SELECT now FROM stamp) THEN 1 ELSE throttle.hits+1 END,
            expires=CASE WHEN throttle.expires<=(SELECT now FROM stamp) THEN EXCLUDED.expires ELSE throttle.expires END
        RETURNING hits`, digest(bucket), int64(window/time.Second)).Scan(&hits)
	if err != nil {
		return err
	}
	if hits > limit {
		return problem(http.StatusTooManyRequests, "操作过于频繁，请稍后再试。")
	}
	return nil
}

func field(body map[string]any, key string, limit int, required bool) (string, error) {
	value, present := body[key]
	if !present {
		value = ""
	}
	raw, valid := value.(string)
	if !valid || utf8.RuneCountInString(raw) > limit || (required && strings.TrimSpace(raw) == "") {
		return "", problem(http.StatusBadRequest, "请检查 "+key+" 字段，最长 "+strconv.Itoa(limit)+" 个字符。")
	}
	return strings.TrimSpace(raw), nil
}

func passwordHash(password string, salt []byte) ([]byte, error) {
	return pbkdf2.Key(sha256.New, password, salt, 420000, 32)
}

func (s *server) authenticate(w http.ResponseWriter, r *http.Request, mode string) error {
	var body map[string]any
	if err := readJSON(w, r, 8192, &body); err != nil {
		return err
	}
	email, err := field(body, "email", 254, true)
	if err != nil {
		return err
	}
	email = strings.ToLower(email)
	if !emailPattern.MatchString(email) || strings.ContainsFunc(email, unicode.IsSpace) {
		return problem(http.StatusBadRequest, "请输入有效的邮箱地址。")
	}
	password, ok := body["password"].(string)
	size := utf8.RuneCountInString(password)
	if !ok || size < 1 || size > 256 {
		return problem(http.StatusBadRequest, "请输入有效密码。")
	}
	if mode != "login" && size < 8 {
		return problem(http.StatusBadRequest, "密码至少需要 8 个字符。")
	}

	ctx := r.Context()
	ipLimit := 30
	if mode == "login" {
		ipLimit = 60
	}
	if err := s.throttle(ctx, "auth-ip:"+mode+":"+s.clientIP(r), ipLimit, 15*time.Minute); err != nil {
		return err
	}
	if err := s.throttle(ctx, "auth:"+mode+":"+email, 16, 15*time.Minute); err != nil {
		return err
	}

	var code, codeKey string
	if mode == "register" {
		code, _ = body["verification_code"].(string)
		if !registrationDigits.MatchString(strings.TrimSpace(code)) {
			return problem(http.StatusBadRequest, "请输入邮件中的 6 位验证码。旧版客户端可在网页注册。")
		}
		code = strings.TrimSpace(code)
		codeKey = registrationKey()
		if codeKey == "" {
			return problem(http.StatusServiceUnavailable, "邮件验证暂不可用，请稍后再试。")
		}
	}

	var id int64
	var salt, stored, newHash []byte
	var nickname, suppliedRecovery, nextRecovery string
	if mode == "login" {
		err := s.db.QueryRow(ctx, "SELECT id,salt,password_hash FROM users WHERE email=$1", email).Scan(&id, &salt, &stored)
		if errors.Is(err, pgx.ErrNoRows) {
			// Perform the same password work for an unregistered address.
			salt = make([]byte, 16)
		} else if err != nil {
			return err
		}
		predicted, err := passwordHash(password, salt)
		if err != nil {
			return err
		}
		if subtle.ConstantTimeCompare(predicted, stored) != 1 {
			return problem(http.StatusUnauthorized, "邮箱或密码不正确。")
		}
	} else {
		if mode == "register" {
			nickname, err = field(body, "nickname", 40, true)
		} else {
			suppliedRecovery, err = field(body, "recovery_code", 128, true)
		}
		if err != nil {
			return err
		}
		salt = make([]byte, 16)
		if _, err := rand.Read(salt); err != nil {
			return err
		}
		newHash, err = passwordHash(password, salt)
		if err != nil {
			return err
		}
		nextRecovery, err = tokenValue(18)
		if err != nil {
			return err
		}
	}
	token, err := tokenValue(32)
	if err != nil {
		return err
	}
	tx, err := writeTx(ctx, s.db)
	if err != nil {
		return err
	}
	defer tx.Rollback(context.Background())

	switch mode {
	case "register":
		verified, err := consumeRegistrationCode(ctx, tx, codeKey, email, code)
		if err != nil {
			return err
		}
		if !verified {
			if err := tx.Commit(ctx); err != nil {
				return err
			}
			return problem(http.StatusBadRequest, "验证码错误、已过期或已用完，请重新获取。")
		}
		err = tx.QueryRow(ctx, "INSERT INTO users(email,nickname,salt,password_hash,recovery_hash) VALUES($1,$2,$3,$4,$5) ON CONFLICT DO NOTHING RETURNING id",
			email, nickname, salt, newHash, digest(nextRecovery)).Scan(&id)
		if errors.Is(err, pgx.ErrNoRows) {
			return problem(http.StatusConflict, "这个邮箱已经注册。")
		}
		if err != nil {
			return err
		}
	case "recover":
		var recovery string
		err := tx.QueryRow(ctx, "SELECT id,recovery_hash FROM users WHERE email=$1 FOR UPDATE", email).Scan(&id, &recovery)
		if err != nil && !errors.Is(err, pgx.ErrNoRows) {
			return err
		}
		if subtle.ConstantTimeCompare([]byte(recovery), []byte(digest(suppliedRecovery))) != 1 {
			return problem(http.StatusUnauthorized, "邮箱或恢复码不正确。")
		}
		if _, err := tx.Exec(ctx, "UPDATE users SET salt=$1,password_hash=$2,recovery_hash=$3 WHERE id=$4", salt, newHash, digest(nextRecovery), id); err != nil {
			return err
		}
		if _, err := tx.Exec(ctx, "DELETE FROM sessions WHERE user_id=$1", id); err != nil {
			return err
		}
	case "login":
		var currentHash []byte
		err := tx.QueryRow(ctx, "SELECT password_hash FROM users WHERE id=$1 FOR UPDATE", id).Scan(&currentHash)
		if err != nil && !errors.Is(err, pgx.ErrNoRows) {
			return err
		}
		if !bytes.Equal(currentHash, stored) {
			return problem(http.StatusUnauthorized, "邮箱或密码不正确。")
		}
	}
	if old := sessionToken(r); old != "" {
		if _, err := tx.Exec(ctx, "DELETE FROM sessions WHERE token=$1", digest(old)); err != nil {
			return err
		}
	}
	if _, err := tx.Exec(ctx, "INSERT INTO sessions(token,user_id,expires) VALUES($1,$2,"+epochSeconds+"+$3)", digest(token), id, int64(sessionSeconds)); err != nil {
		return err
	}
	var u user
	if err := tx.QueryRow(ctx, "SELECT id,email,nickname,role FROM users WHERE id=$1", id).Scan(&u.ID, &u.Email, &u.Nickname, &u.Role); err != nil {
		return err
	}
	if err := tx.Commit(ctx); err != nil {
		return err
	}
	s.setSession(w, token)
	result := map[string]any{"user": u}
	if nextRecovery != "" {
		result["recovery_code"] = nextRecovery
	}
	writeJSON(w, http.StatusOK, result)
	return nil
}

func (s *server) logout(w http.ResponseWriter, r *http.Request) error {
	if _, err := s.requireUser(r); err != nil {
		return err
	}
	var body map[string]any
	if err := readJSON(w, r, 16384, &body); err != nil {
		return err
	}
	if _, err := s.db.Exec(r.Context(), "DELETE FROM sessions WHERE token=$1", digest(sessionToken(r))); err != nil {
		return err
	}
	s.setSession(w, "")
	writeJSON(w, http.StatusOK, map[string]bool{"ok": true})
	return nil
}
