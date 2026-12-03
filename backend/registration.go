package main

import (
	"context"
	"crypto/hmac"
	"crypto/rand"
	"crypto/sha256"
	"crypto/subtle"
	"crypto/tls"
	"encoding/base64"
	"encoding/hex"
	"errors"
	"fmt"
	"log"
	"math/big"
	"mime"
	"net"
	"net/http"
	"net/mail"
	"net/smtp"
	"os"
	"regexp"
	"strings"
	"time"
	"unicode"

	"github.com/jackc/pgx/v5"
)

const registrationCodeDuration = 10 * time.Minute
const registrationResendDelay = time.Minute

var registrationDigits = regexp.MustCompile(`^[0-9]{6}$`)

func registrationKey() string {
	key := os.Getenv("CAMPUS_REGISTRATION_CODE_KEY")
	if len(key) < 32 {
		return ""
	}
	return key
}

func registrationDigest(key, email, id, code string) string {
	hash := hmac.New(sha256.New, []byte(key))
	_, _ = hash.Write([]byte("register\x00" + email + "\x00" + id + "\x00" + code))
	return hex.EncodeToString(hash.Sum(nil))
}

func validMailAddress(value string) bool {
	address, err := mail.ParseAddress(value)
	return err == nil && address.Address == value &&
		emailPattern.MatchString(value) &&
		!strings.ContainsFunc(value, func(ch rune) bool {
			return ch > unicode.MaxASCII || unicode.IsControl(ch) || unicode.IsSpace(ch)
		})
}

func (s *server) requestRegistrationCode(w http.ResponseWriter, r *http.Request) error {
	var body map[string]any
	if err := readJSON(w, r, 8192, &body); err != nil {
		return err
	}
	email, err := field(body, "email", 254, true)
	if err != nil {
		return err
	}
	email = strings.ToLower(email)
	if !validMailAddress(email) {
		return problem(http.StatusBadRequest, "请输入有效的邮箱地址。")
	}
	key := registrationKey()
	send := s.sendRegistrationMail
	if send == nil {
		cfg := registrationSMTPConfig()
		if cfg == nil {
			return problem(http.StatusServiceUnavailable, "邮件服务暂不可用，请稍后再试。")
		}
		send = cfg.send
	}
	if key == "" {
		return problem(http.StatusServiceUnavailable, "邮件服务暂不可用，请稍后再试。")
	}
	ctx := r.Context()
	if err := s.throttle(ctx, "register-code-ip:"+s.clientIP(r), 90, time.Hour); err != nil {
		return err
	}
	if err := s.throttle(ctx, "register-code-email:"+email, 5, time.Hour); err != nil {
		return err
	}
	id := profileID()
	sendNeeded, err := s.reserveRegistrationCode(ctx, email, id)
	if err != nil {
		return err
	}
	if sendNeeded {
		value, err := rand.Int(rand.Reader, big.NewInt(1_000_000))
		if err != nil {
			return err
		}
		code := fmt.Sprintf("%06d", value)
		mailCtx, cancel := context.WithTimeout(ctx, 12*time.Second)
		err = send(mailCtx, email, code)
		cancel()

		// Complete or release the reservation even when the HTTP client disconnects.
		finishCtx, finish := context.WithTimeout(context.WithoutCancel(ctx), 4*time.Second)
		defer finish()
		if err != nil {
			log.Printf("registration email failed (%T)", err)
			if _, cleanupErr := s.db.Exec(finishCtx, `DELETE FROM registration_code_requests WHERE email=$1 AND request_id=$2`, email, id); cleanupErr != nil {
				log.Printf("registration reservation cleanup failed (%T)", cleanupErr)
			}
			return problem(http.StatusServiceUnavailable, "邮件发送失败，请稍后再试。")
		}
		tx, err := writeTx(finishCtx, s.db)
		if err != nil {
			return err
		}
		defer tx.Rollback(context.Background())
		_, err = tx.Exec(finishCtx, `INSERT INTO registration_codes(email,code_digest,expires_at,attempts,request_id)
			SELECT email,$3,`+epochSeconds+`+$4,0,request_id
			FROM registration_code_requests WHERE email=$1 AND request_id=$2
				AND NOT EXISTS (SELECT 1 FROM users WHERE lower(email)=$1)
			ON CONFLICT(email) DO UPDATE SET code_digest=EXCLUDED.code_digest,
				expires_at=EXCLUDED.expires_at,attempts=0,request_id=EXCLUDED.request_id`,
			email, id, registrationDigest(key, email, id, code), int64(registrationCodeDuration/time.Second))
		if err != nil {
			return err
		}
		if err := tx.Commit(finishCtx); err != nil {
			return err
		}
	}
	writeJSON(w, http.StatusOK, map[string]any{"ok": true, "retry_after": int(registrationResendDelay / time.Second)})
	return nil
}

func (s *server) reserveRegistrationCode(ctx context.Context, email, id string) (bool, error) {
	tx, err := writeTx(ctx, s.db)
	if err != nil {
		return false, err
	}
	defer tx.Rollback(context.Background())
	if _, err := tx.Exec(ctx, `DELETE FROM registration_codes WHERE expires_at<=`+epochSeconds); err != nil {
		return false, err
	}
	if _, err := tx.Exec(ctx, `DELETE FROM registration_code_requests WHERE requested_at<=`+epochSeconds+`-3600`); err != nil {
		return false, err
	}
	var reservation string
	err = tx.QueryRow(ctx, `INSERT INTO registration_code_requests(email,requested_at,request_id)
		VALUES($1,`+epochSeconds+`,$2)
		ON CONFLICT(email) DO UPDATE SET requested_at=EXCLUDED.requested_at,request_id=EXCLUDED.request_id
		WHERE registration_code_requests.requested_at<=EXCLUDED.requested_at-$3
		RETURNING request_id`, email, id, int64(registrationResendDelay/time.Second)).Scan(&reservation)
	if errors.Is(err, pgx.ErrNoRows) {
		return false, problem(http.StatusTooManyRequests, "发送过于频繁，请稍后再试。")
	}
	if err != nil {
		return false, err
	}
	var exists bool
	err = tx.QueryRow(ctx, `SELECT EXISTS(SELECT 1 FROM users WHERE lower(email)=$1)`, email).Scan(&exists)
	if err != nil {
		return false, err
	}
	return !exists, tx.Commit(ctx)
}

// A failed match increments the attempt count in the caller's transaction.
func consumeRegistrationCode(ctx context.Context, tx pgx.Tx, key, email, code string) (bool, error) {
	var id, storedDigest string
	var attempts int
	err := tx.QueryRow(ctx, `SELECT request_id,code_digest,attempts FROM registration_codes
		WHERE email=$1 AND expires_at>`+epochSeconds+` FOR UPDATE`, email).Scan(&id, &storedDigest, &attempts)
	if errors.Is(err, pgx.ErrNoRows) || (err == nil && attempts >= 5) {
		return false, nil
	}
	if err != nil {
		return false, err
	}
	if subtle.ConstantTimeCompare([]byte(storedDigest), []byte(registrationDigest(key, email, id, code))) != 1 {
		_, err = tx.Exec(ctx, `UPDATE registration_codes SET attempts=attempts+1 WHERE email=$1`, email)
		return false, err
	}
	if _, err := tx.Exec(ctx, `DELETE FROM registration_codes WHERE email=$1`, email); err != nil {
		return false, err
	}
	_, err = tx.Exec(ctx, `DELETE FROM registration_code_requests WHERE email=$1`, email)
	return true, err
}

type registrationSMTP struct {
	host, port, security, user, password, from string
}

type smtpLoginAuth struct {
	user, password string
}

func (auth smtpLoginAuth) Start(server *smtp.ServerInfo) (string, []byte, error) {
	if !server.TLS {
		return "", nil, errors.New("SMTP LOGIN requires TLS")
	}
	return "LOGIN", nil, nil
}

func (auth smtpLoginAuth) Next(challenge []byte, more bool) ([]byte, error) {
	if !more {
		return nil, nil
	}
	switch strings.ToLower(strings.TrimSpace(string(challenge))) {
	case "username:", "user name:":
		return []byte(auth.user), nil
	case "password:":
		return []byte(auth.password), nil
	default:
		return nil, errors.New("unexpected SMTP LOGIN challenge")
	}
}

func registrationSMTPConfig() *registrationSMTP {
	user := strings.TrimSpace(os.Getenv("CAMPUS_SMTP_USER"))
	security := strings.ToLower(envOr("CAMPUS_SMTP_SECURITY", "tls"))
	defaultPort := "465"
	if security == "starttls" {
		defaultPort = "587"
	}
	config := &registrationSMTP{
		host: envOr("CAMPUS_SMTP_HOST", "smtp.qq.com"), port: envOr("CAMPUS_SMTP_PORT", defaultPort),
		security: security, user: user,
		password: os.Getenv("CAMPUS_SMTP_PASSWORD"), from: envOr("CAMPUS_SMTP_FROM", user),
	}
	if !validMailAddress(config.from) || config.password == "" || config.user == "" ||
		(config.security != "tls" && config.security != "starttls") {
		return nil
	}
	return config
}

func (cfg registrationSMTP) send(ctx context.Context, address, code string) error {
	tlsConfig := &tls.Config{MinVersion: tls.VersionTLS12, ServerName: cfg.host}
	serverAddress := net.JoinHostPort(cfg.host, cfg.port)
	var dialer net.Dialer
	conn, err := dialer.DialContext(ctx, "tcp", serverAddress)
	if err != nil {
		return err
	}
	defer conn.Close()
	stop := context.AfterFunc(ctx, func() { _ = conn.Close() })
	defer stop()
	if deadline, ok := ctx.Deadline(); ok {
		if err := conn.SetDeadline(deadline); err != nil {
			return err
		}
	}
	var transport net.Conn = conn
	if cfg.security == "tls" {
		secured := tls.Client(conn, tlsConfig)
		if err := secured.HandshakeContext(ctx); err != nil {
			return err
		}
		transport = secured
	}
	client, err := smtp.NewClient(transport, cfg.host)
	if err != nil {
		return err
	}
	defer client.Close()
	if cfg.security == "starttls" {
		if err := client.StartTLS(tlsConfig); err != nil {
			return err
		}
	}
	var auth smtp.Auth
	_, mechanisms := client.Extension("AUTH")
	choices := strings.Fields(strings.ToUpper(mechanisms))
	for _, mechanism := range choices {
		if mechanism == "PLAIN" {
			auth = smtp.PlainAuth("", cfg.user, cfg.password, cfg.host)
			break
		}
		if mechanism == "LOGIN" {
			auth = smtpLoginAuth{cfg.user, cfg.password}
		}
	}
	if auth == nil {
		return errors.New("SMTP AUTH PLAIN or LOGIN is required")
	}
	if err := client.Auth(auth); err != nil {
		return err
	}
	if err := client.Mail(cfg.from); err != nil {
		return err
	}
	if err := client.Rcpt(address); err != nil {
		return err
	}
	writer, err := client.Data()
	if err != nil {
		return err
	}
	subject := mime.QEncoding.Encode("UTF-8", "琴园有猫注册验证码")
	body := base64.StdEncoding.EncodeToString([]byte(fmt.Sprintf(
		"你的琴园有猫注册验证码是 %s，10 分钟内有效。\r\n若你没有申请注册，请忽略此邮件。\r\n", code)))
	_, err = fmt.Fprintf(writer,
		"From: %s\r\nTo: %s\r\nSubject: %s\r\nMIME-Version: 1.0\r\nDate: %s\r\n"+
			"Content-Type: text/plain; charset=UTF-8\r\nContent-Transfer-Encoding: base64\r\n\r\n",
		cfg.from, address, subject, time.Now().Format(time.RFC1123Z))
	if err != nil {
		return err
	}
	for len(body) > 0 {
		lineLength := min(76, len(body))
		if _, err := fmt.Fprintf(writer, "%s\r\n", body[:lineLength]); err != nil {
			return err
		}
		body = body[lineLength:]
	}
	return writer.Close()
}
