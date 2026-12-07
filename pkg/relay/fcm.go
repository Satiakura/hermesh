package relay

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"regexp"
	"time"

	"golang.org/x/oauth2"
)

// FCMScope is required by the Firebase Cloud Messaging HTTP v1 send API.
const FCMScope = "https://www.googleapis.com/auth/firebase.messaging"

var fcmProjectID = regexp.MustCompile(`^[A-Za-z0-9][A-Za-z0-9_.-]{0,127}$`)

// FCM sends data-only Android notifications. A server credential can be
// supplied through any OAuth2 token source, such as Google ADC.
type FCM struct {
	endpoint string
	client   *http.Client
	tokens   oauth2.TokenSource
}

func NewFCM(project string, tokens oauth2.TokenSource) (*FCM, error) {
	if !fcmProjectID.MatchString(project) || tokens == nil {
		return nil, errors.New("FCM needs a valid project ID and OAuth2 token source")
	}
	return &FCM{
		endpoint: "https://fcm.googleapis.com/v1/projects/" + project + "/messages:send",
		client: &http.Client{Timeout: 30 * time.Second, CheckRedirect: func(*http.Request, []*http.Request) error {
			return http.ErrUseLastResponse // never send an access token to another URL
		}},
		tokens: oauth2.ReuseTokenSource(nil, tokens),
	}, nil
}

type fcmMessage struct {
	Token   string            `json:"token"`
	Data    map[string]string `json:"data"`
	Android fcmAndroid        `json:"android"`
}

type fcmAndroid struct {
	TTL      string `json:"ttl"`
	Priority string `json:"priority"`
}

func (f *FCM) Push(ctx context.Context, p Push) error {
	if p.Token == "" || p.Data["n"] == "" || len(p.Payload) != 0 {
		return errors.New("FCM needs an Android token and a sealed data payload")
	}
	size := 0
	for key, value := range p.Data {
		switch key {
		case "n", "k", "t":
			size += len(key) + len(value)
		default:
			return errors.New("FCM payload has an unsupported data key")
		}
	}
	if size > 4096 {
		return errors.New("FCM payload exceeds 4096 bytes")
	}
	if err := ctx.Err(); err != nil {
		return err
	}
	access, err := f.tokens.Token()
	if err != nil || !access.Valid() {
		return errors.New("could not get an FCM access token")
	}
	priority := "NORMAL"
	if p.Urgent {
		priority = "HIGH"
	}
	body, err := json.Marshal(struct {
		Message fcmMessage `json:"message"`
	}{Message: fcmMessage{Token: p.Token, Data: p.Data, Android: fcmAndroid{TTL: "3600s", Priority: priority}}})
	if err != nil {
		return err
	}
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, f.endpoint, bytes.NewReader(body))
	if err != nil {
		return errors.New("could not create an FCM request")
	}
	req.Header.Set("Authorization", "Bearer "+access.AccessToken)
	req.Header.Set("Content-Type", "application/json")
	res, err := f.client.Do(req)
	if err != nil {
		if ctx.Err() != nil {
			return ctx.Err()
		}
		return errors.New("FCM request failed")
	}
	defer res.Body.Close()
	_, _ = io.Copy(io.Discard, io.LimitReader(res.Body, 4096))
	if res.StatusCode != http.StatusOK {
		// Do not return Google's response body: it may refer to the token.
		return fmt.Errorf("FCM returned HTTP %d", res.StatusCode)
	}
	return nil
}
