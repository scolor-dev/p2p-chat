package device

import (
	"context"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"testing"

	"github.com/scolor-dev/p2p-chat/services/signaling/internal/auth"
	"github.com/scolor-dev/p2p-chat/services/signaling/internal/store"
)

func TestVerifyDevice(t *testing.T) {
	ctx := context.Background()

	s, err := store.Open(filepath.Join(t.TempDir(), "test.db"))
	if err != nil {
		t.Fatal(err)
	}
	defer s.Close()

	_, device, token, err := s.CreateUserWithDevice(
		ctx,
		"Test Pixel",
		"AQIDBA==",
	)
	if err != nil {
		t.Fatal(err)
	}

	handler := Handler{Store: s}
	verify := auth.Require(s, handler.VerifyDevice)

	t.Run("有効なトークン", func(t *testing.T) {
		req := httptest.NewRequest(
			http.MethodGet,
			"/devices/me/verify",
			nil,
		)
		req.Header.Set("Authorization", "Bearer "+token)

		rec := httptest.NewRecorder()
		verify(rec, req)

		if rec.Code != http.StatusNoContent {
			t.Fatalf("status = %d, want 204", rec.Code)
		}
	})

	t.Run("不正なトークン", func(t *testing.T) {
		req := httptest.NewRequest(
			http.MethodGet,
			"/devices/me/verify",
			nil,
		)
		req.Header.Set("Authorization", "Bearer invalid-token")

		rec := httptest.NewRecorder()
		verify(rec, req)

		if rec.Code != http.StatusUnauthorized {
			t.Fatalf("status = %d, want 401", rec.Code)
		}
	})

	t.Run("認証情報なし", func(t *testing.T) {
		req := httptest.NewRequest(
			http.MethodGet,
			"/devices/me/verify",
			nil,
		)

		rec := httptest.NewRecorder()
		verify(rec, req)

		if rec.Code != http.StatusUnauthorized {
			t.Fatalf("status = %d, want 401", rec.Code)
		}
	})

	if err := s.RevokeDevice(ctx, device.ID); err != nil {
		t.Fatal(err)
	}

	t.Run("失効済み端末", func(t *testing.T) {
		req := httptest.NewRequest(
			http.MethodGet,
			"/devices/me/verify",
			nil,
		)
		req.Header.Set("Authorization", "Bearer "+token)

		rec := httptest.NewRecorder()
		verify(rec, req)

		if rec.Code != http.StatusUnauthorized {
			t.Fatalf("status = %d, want 401", rec.Code)
		}
	})
}
