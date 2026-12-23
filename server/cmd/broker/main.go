package main

import (
	"context"
	"crypto/rand"
	"encoding/hex"
	"flag"
	"fmt"
	"log"
	"net/http"
	"os"
	"os/signal"
	"syscall"
	"time"

	"github.com/haseebicious/kinconsole/server/internal/api"
	"github.com/haseebicious/kinconsole/server/internal/auth"
	"github.com/haseebicious/kinconsole/server/internal/hub"
	"github.com/haseebicious/kinconsole/server/internal/store"
)

func main() {
	hashPass := flag.String("hash-password", "", "Generate an Argon2id PHC hash for ADMIN_PASSWORD_HASH and exit")
	flag.Parse()

	if *hashPass != "" {
		h, err := auth.HashPasswordArgon2id(*hashPass)
		if err != nil {
			log.Fatalf("hash error: %v", err)
		}
		fmt.Println(h)
		return
	}

	listenAddr := envOr("KINCONSOLE_LISTEN", ":8080")
	dataPath := envOr("KINCONSOLE_DATA_FILE", "/data/state.json")
	householdID := envOr("KINCONSOLE_HOUSEHOLD_ID", "home-default")
	adminHash := os.Getenv("ADMIN_PASSWORD_HASH")
	if adminHash == "" {
		if devPass := os.Getenv("ADMIN_PASSWORD_DEV"); devPass != "" {
			var err error
			adminHash, err = auth.HashPasswordArgon2id(devPass)
			if err != nil {
				log.Fatalf("failed to hash ADMIN_PASSWORD_DEV: %v", err)
			}
			log.Println("WARNING: Using ADMIN_PASSWORD_DEV; set ADMIN_PASSWORD_HASH (Argon2id) in production.")
		} else {
			log.Println("WARNING: ADMIN_PASSWORD_HASH not set; web dashboard login disabled until configured.")
		}
	}

	sessionSecret := envOr("SESSION_SECRET", randomHex(32))
	enrollmentSecret := envOr("ENROLLMENT_SECRET", randomHex(32))
	turnSecret := envOr("TURN_SECRET", "change-me-turn-secret")
	turnDomain := envOr("TURN_DOMAIN", "turn.example.com")
	secureCookies := envOr("SECURE_COOKIES", "true") != "false"

	st, err := store.Open(dataPath)
	if err != nil {
		log.Fatalf("open state store %s: %v", dataPath, err)
	}

	h := hub.New(st)
	srv := api.NewServer(api.Config{
		HouseholdID:       householdID,
		AdminPasswordHash: adminHash,
		SessionSecret:     sessionSecret,
		EnrollmentSecret:  enrollmentSecret,
		TurnSecret:        turnSecret,
		TurnDomain:        turnDomain,
		SecureCookies:     secureCookies,
	}, st, h)

	httpServer := &http.Server{
		Addr:              listenAddr,
		Handler:           srv.Handler(),
		ReadHeaderTimeout: 10 * time.Second,
		IdleTimeout:       120 * time.Second,
	}

	go func() {
		log.Printf("KinConsole broker listening on %s (household=%s, turn_domain=%s)", listenAddr, householdID, turnDomain)
		if err := httpServer.ListenAndServe(); err != nil && err != http.ErrServerClosed {
			log.Fatalf("http server error: %v", err)
		}
	}()

	sigCh := make(chan os.Signal, 1)
	signal.Notify(sigCh, syscall.SIGINT, syscall.SIGTERM)
	<-sigCh

	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	_ = httpServer.Shutdown(ctx)
}

func envOr(key, fallback string) string {
	if v := os.Getenv(key); v != "" {
		return v
	}
	return fallback
}

func randomHex(n int) string {
	b := make([]byte, n)
	_, _ = rand.Read(b)
	return hex.EncodeToString(b)
}
