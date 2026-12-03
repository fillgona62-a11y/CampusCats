package main

import (
	"context"
	"encoding/json"
	"errors"
	"net/http"
	"net/url"
	"strconv"
	"strings"
	"time"
	"unicode/utf8"

	"github.com/jackc/pgx/v5"
)

type agentProvider struct {
	BaseURL     string `json:"base_url"`
	ChatModel   string `json:"chat_model"`
	VisionModel string `json:"vision_model"`
	Protocol    string `json:"protocol"`
}

func readProvider(ctx context.Context, db dbQuery, owner int64) (*agentProvider, error) {
	var provider agentProvider
	err := db.QueryRow(ctx, `SELECT base_url,chat_model,vision_model,protocol FROM agent_providers WHERE owner=$1`, owner).
		Scan(&provider.BaseURL, &provider.ChatModel, &provider.VisionModel, &provider.Protocol)
	if errors.Is(err, pgx.ErrNoRows) {
		return nil, nil
	}
	return &provider, err
}

func (s *server) agentSettings(w http.ResponseWriter, r *http.Request) error {
	account, err := s.requireUser(r)
	if err != nil {
		return err
	}
	personal, err := readProvider(r.Context(), s.db, account.ID)
	if err != nil {
		return err
	}
	result := map[string]*agentProvider{"personal": personal}
	if account.Role == "reviewer" {
		shared, err := readProvider(r.Context(), s.db, 0)
		if err != nil {
			return err
		}
		result["shared"] = shared
	}
	writeJSON(w, http.StatusOK, result)
	return nil
}

func agentField(body map[string]any, key string, limit int, required bool) (string, error) {
	var value string
	if raw, exists := body[key]; exists {
		var valid bool
		value, valid = raw.(string)
		if !valid || utf8.RuneCountInString(value) > limit || strings.IndexFunc(value, func(ch rune) bool {
			return ch < 32 || ch == 127
		}) >= 0 {
			return "", problem(http.StatusBadRequest, "接入参数格式无效。")
		}
	}
	value = strings.TrimSpace(value)
	if required && value == "" {
		return "", problem(http.StatusBadRequest, "请填写接口地址、对话模型和 API Key。")
	}
	return value, nil
}

func normalizeProviderURL(value string) (string, error) {
	address, err := url.Parse(value)
	if err != nil || address.Scheme != "https" || address.Hostname() == "" || address.User != nil ||
		address.RawQuery != "" || address.Fragment != "" || strings.ContainsAny(value, " \\") ||
		strings.IndexFunc(value, func(ch rune) bool { return ch > 127 }) >= 0 {
		return "", problem(http.StatusBadRequest, "请填写服务商的 HTTPS 接口地址，查询参数和密钥请勿写入地址。")
	}
	if port := address.Port(); port != "" {
		if number, err := strconv.ParseUint(port, 10, 16); err != nil || number == 0 {
			return "", problem(http.StatusBadRequest, "请填写服务商的 HTTPS 接口地址，查询参数和密钥请勿写入地址。")
		}
	}
	return strings.TrimRight(strings.TrimSuffix(strings.TrimRight(value, "/"), "/chat/completions"), "/"), nil
}

func readProviderInput(body map[string]any, target string) (agentProvider, string, error) {
	var provider agentProvider
	value, err := agentField(body, "base_url", 400, true)
	if err != nil {
		return provider, "", err
	}
	if provider.BaseURL, err = normalizeProviderURL(value); err != nil {
		return provider, "", err
	}
	if provider.ChatModel, err = agentField(body, "chat_model", 160, target != "vision"); err != nil {
		return provider, "", err
	}
	if provider.VisionModel, err = agentField(body, "vision_model", 160, false); err != nil {
		return provider, "", err
	}
	if target == "vision" && provider.VisionModel == "" {
		return provider, "", problem(http.StatusBadRequest, "请填写视觉模型。")
	}
	provider.Protocol = "tools"
	if raw, exists := body["protocol"]; exists {
		provider.Protocol, _ = raw.(string)
	}
	if provider.Protocol != "tools" && provider.Protocol != "chat" {
		return provider, "", problem(http.StatusBadRequest, "未知的接口类型。")
	}
	key, err := agentField(body, "api_key", 2048, false)
	if err != nil {
		return provider, "", err
	}
	if strings.Contains(key, " ") || strings.IndexFunc(key, func(ch rune) bool { return ch > 127 }) >= 0 {
		return provider, "", problem(http.StatusBadRequest, "API Key 格式无效。")
	}
	return provider, key, nil
}

func (s *server) configureAgent(w http.ResponseWriter, r *http.Request) error {
	account, err := s.requireUser(r)
	if err != nil {
		return err
	}
	var body map[string]any
	if err := readJSON(w, r, 8192, &body); err != nil {
		return err
	}
	owner := account.ID
	switch body["scope"] {
	case "personal":
	case "shared":
		if account.Role != "reviewer" {
			return problem(http.StatusForbidden, "需要审核员权限。")
		}
		owner = 0
	default:
		return problem(http.StatusBadRequest, "请选择个人配置或校园共用配置。")
	}
	action, _ := body["action"].(string)
	switch action {
	case "remove":
		tx, err := writeTx(r.Context(), s.db)
		if err != nil {
			return err
		}
		defer tx.Rollback(context.Background())
		if _, err := tx.Exec(r.Context(), "DELETE FROM agent_providers WHERE owner=$1", owner); err != nil {
			return err
		}
		if err := tx.Commit(r.Context()); err != nil {
			return err
		}
	case "save", "test":
		target := ""
		if action == "test" {
			if value, exists := body["test_target"]; exists {
				var ok bool
				target, ok = value.(string)
				if !ok || (target != "" && target != "chat" && target != "vision") {
					return problem(http.StatusBadRequest, "请选择对话或视觉连接测试。")
				}
			}
		}
		provider, key, err := readProviderInput(body, target)
		if err != nil {
			return err
		}
		if action == "test" {
			if err := s.throttle(r.Context(), "provider-test:"+strconv.FormatInt(account.ID, 10), 30, time.Hour); err != nil {
				return err
			}
			return internalResult(w, r, "agent-test", struct {
				agentProvider
				Owner  int64  `json:"owner"`
				Key    string `json:"api_key"`
				Target string `json:"test_target,omitempty"`
			}{provider, owner, key, target})
		}
		if err := s.saveProvider(r, owner, provider, key); err != nil {
			return err
		}
	default:
		return problem(http.StatusBadRequest, "未知的配置操作。")
	}
	writeJSON(w, http.StatusOK, map[string]bool{"ok": true})
	return nil
}

func (s *server) saveProvider(r *http.Request, owner int64, provider agentProvider, key string) error {
	ctx := r.Context()
	tx, err := writeTx(ctx, s.db)
	if err != nil {
		return err
	}
	defer tx.Rollback(context.Background())
	if key == "" {
		updated, err := tx.Exec(ctx, `UPDATE agent_providers SET chat_model=$2,vision_model=$3,protocol=$4
			WHERE owner=$1 AND base_url=$5`, owner, provider.ChatModel, provider.VisionModel, provider.Protocol, provider.BaseURL)
		if err != nil {
			return err
		}
		if updated.RowsAffected() == 0 {
			return problem(http.StatusBadRequest, "首次接入或更换地址时，请输入该服务的 API Key。")
		}
	} else {
		// Serialize initial Fernet key creation with writes made by the rollback API.
		encryptCtx, cancel := context.WithTimeout(ctx, 4*time.Second)
		defer cancel()
		endpoint := visionConfig()
		var encrypted struct {
			Token []byte `json:"token"`
		}
		if err := endpoint.call(r.WithContext(encryptCtx), "agent-encrypt", map[string]string{"api_key": key}, &encrypted); err != nil {
			return err
		}
		if len(encrypted.Token) == 0 {
			return errors.New("empty encrypted agent key")
		}
		if _, err := tx.Exec(ctx, `INSERT INTO agent_providers(owner,base_url,chat_model,vision_model,protocol,secret)
			VALUES ($1,$2,$3,$4,$5,$6) ON CONFLICT(owner) DO UPDATE SET base_url=excluded.base_url,
			chat_model=excluded.chat_model,vision_model=excluded.vision_model,protocol=excluded.protocol,secret=excluded.secret`,
			owner, provider.BaseURL, provider.ChatModel, provider.VisionModel, provider.Protocol, encrypted.Token); err != nil {
			return err
		}
	}
	return tx.Commit(ctx)
}

func (s *server) agentStatus(w http.ResponseWriter, r *http.Request) error {
	account, err := s.currentUser(r)
	if err != nil {
		return err
	}
	body := map[string]int64{}
	if account != nil {
		body["_user_id"] = account.ID
	}
	return internalResult(w, r, "agent-status", body)
}

func (s *server) agentChat(w http.ResponseWriter, r *http.Request) error {
	account, err := s.currentUser(r)
	if err != nil {
		return err
	}
	actor := "guest:" + s.clientIP(r)
	if account != nil {
		actor = "user:" + strconv.FormatInt(account.ID, 10)
	}
	if err := s.throttle(r.Context(), "agent:"+actor, 60, time.Hour); err != nil {
		return err
	}
	var body map[string]json.RawMessage
	if err := readJSON(w, r, photoRequestLimit, &body); err != nil {
		return err
	}
	delete(body, "_user_id")
	if account != nil {
		body["_user_id"], _ = json.Marshal(account.ID)
	}
	return internalResult(w, r, "agent-chat", body)
}
