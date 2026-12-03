package main

import (
	"bytes"
	"context"
	"crypto/rand"
	"crypto/subtle"
	"errors"
	"log"
	"net/http"
	"os"
	"path/filepath"
	"time"
	"unicode/utf8"

	"github.com/jackc/pgx/v5"
)

func (s *server) deleteAccount(w http.ResponseWriter, r *http.Request) error {
	u, err := s.requireUser(r)
	if err != nil {
		return err
	}
	var body map[string]any
	if err := readJSON(w, r, 16384, &body); err != nil {
		return err
	}
	password, ok := body["password"].(string)
	if !ok || utf8.RuneCountInString(password) < 1 || utf8.RuneCountInString(password) > 256 {
		return problem(http.StatusBadRequest, "请输入有效密码。")
	}
	ctx := r.Context()
	var salt, stored []byte
	if err := s.db.QueryRow(ctx, "SELECT salt,password_hash FROM users WHERE id=$1", u.ID).Scan(&salt, &stored); err != nil {
		return err
	}
	passwordDigest, err := passwordHash(password, salt)
	if err != nil {
		return err
	}
	if subtle.ConstantTimeCompare(passwordDigest, stored) != 1 {
		return problem(http.StatusForbidden, "密码不正确。")
	}
	anonymized, err := tokenValue(20)
	if err != nil {
		return err
	}
	salt = make([]byte, 16)
	newDigest := make([]byte, 32)
	if _, err := rand.Read(salt); err != nil {
		return err
	}
	if _, err := rand.Read(newDigest); err != nil {
		return err
	}

	tx, err := writeTx(ctx, s.db)
	if err != nil {
		return err
	}
	defer tx.Rollback(context.Background())
	var current []byte
	if err := tx.QueryRow(ctx, "SELECT password_hash FROM users WHERE id=$1 FOR UPDATE", u.ID).Scan(&current); err != nil {
		return err
	}
	if !bytes.Equal(stored, current) {
		return problem(http.StatusForbidden, "密码不正确。")
	}
	media, err := tx.Query(ctx, `SELECT image FROM frames WHERE user_id=$1 UNION
		SELECT s.crop FROM sightings s JOIN frames f ON f.id=s.frame_id WHERE f.user_id=$1 UNION
		SELECT t.image FROM thumbnails t JOIN sightings s ON s.id=t.sighting_id JOIN frames f ON f.id=s.frame_id WHERE f.user_id=$1`, u.ID)
	if err != nil {
		return err
	}
	files, err := pgx.CollectRows(media, pgx.RowTo[string])
	if err != nil {
		return err
	}
	for _, query := range []string{
		"DELETE FROM sessions WHERE user_id=$1",
		"DELETE FROM user_profiles WHERE user_id=$1",
		"DELETE FROM cat_favorites WHERE user_id=$1",
		"DELETE FROM community_votes WHERE user_id=$1 AND sighting_id IN (SELECT sighting_id FROM community_topics WHERE state='poll')",
		"DELETE FROM agent_providers WHERE owner=$1",
		"DELETE FROM spot_checks WHERE user_id=$1",
		"DELETE FROM photo_reviews WHERE user_id=$1",
		"DELETE FROM sightings WHERE frame_id IN (SELECT id FROM frames WHERE user_id=$1)",
		"DELETE FROM frames WHERE user_id=$1",
		"DELETE FROM aliases WHERE submitter=$1",
	} {
		if _, err := tx.Exec(ctx, query, u.ID); err != nil {
			return err
		}
	}
	if _, err := tx.Exec(ctx, `UPDATE users SET email=$1,nickname='',role='member',salt=$2,password_hash=$3,recovery_hash=''
		WHERE id=$4`, "deleted-"+anonymized, salt, newDigest, u.ID); err != nil {
		return err
	}
	if err := tx.Commit(ctx); err != nil {
		return err
	}

	// Media deletion is recoverable maintenance after the database commit. Recheck shared blobs under the upload lock.
	if len(files) > 0 {
		cleanupCtx, stop := context.WithTimeout(context.Background(), 5*time.Second)
		if err := s.pruneRemovedMedia(cleanupCtx, files); err != nil {
			log.Printf("account media cleanup failed (%T)", err)
		}
		stop()
	}
	s.setSession(w, "")
	writeJSON(w, http.StatusOK, map[string]bool{"ok": true})
	return nil
}

func (s *server) pruneRemovedMedia(ctx context.Context, files []string) error {
	tx, err := writeTx(ctx, s.db)
	if err != nil {
		return err
	}
	defer tx.Rollback(context.Background())
	rows, err := tx.Query(ctx, `SELECT discarded.filename FROM unnest($1::text[]) AS discarded(filename)
		WHERE NOT EXISTS (SELECT 1 FROM frames f WHERE f.image=discarded.filename)
		AND NOT EXISTS (SELECT 1 FROM sightings s WHERE s.crop=discarded.filename)
		AND NOT EXISTS (SELECT 1 FROM thumbnails t WHERE t.image=discarded.filename)`, files)
	if err != nil {
		return err
	}
	unreferenced, err := pgx.CollectRows(rows, pgx.RowTo[string])
	if err != nil {
		return err
	}
	for _, filename := range unreferenced {
		if mediaName.MatchString(filename) {
			if err := os.Remove(filepath.Join(s.mediaDir, filename)); err != nil && !errors.Is(err, os.ErrNotExist) {
				return err
			}
		}
	}
	return tx.Commit(ctx)
}
