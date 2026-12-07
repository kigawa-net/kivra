package main

import (
	"context"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"sync"
	"time"
)

const (
	// accountsRefreshInterval is how often the registry is re-read from kivra. The proxy replaces the whole map at once,
	// so a request never sees a half-applied change.
	accountsRefreshInterval = 60 * time.Second
	// accountsFetchTimeout bounds one read of the registry.
	accountsFetchTimeout = 10 * time.Second
	// maxAccountsBody bounds the response body (the accounts are a few hundred bytes each).
	maxAccountsBody = 1 << 20
)

// accountRegistry holds the named accounts. Requests read it under a read lock; the poller swaps the map.
type accountRegistry struct {
	mu sync.RWMutex
	m  map[string]Authorizer
}

func newAccountRegistry(initial map[string]Authorizer) *accountRegistry {
	if initial == nil {
		initial = map[string]Authorizer{}
	}
	return &accountRegistry{m: initial}
}

// get returns the authorizer of id, or nil when the account is not registered.
func (r *accountRegistry) get(id string) Authorizer {
	r.mu.RLock()
	defer r.mu.RUnlock()
	return r.m[id]
}

func (r *accountRegistry) replace(m map[string]Authorizer) {
	r.mu.Lock()
	r.m = m
	r.mu.Unlock()
}

func (r *accountRegistry) size() int {
	r.mu.RLock()
	defer r.mu.RUnlock()
	return len(r.m)
}

// kivraAccountsResponse is the body of GET /api/agent/v1/claude-accounts.
type kivraAccountsResponse struct {
	Accounts []WIFAccount `json:"accounts"`
}

var errAccountsFetch = errors.New("the account registry could not be read")

// fetchKivraAccounts reads the named accounts an operator registered in kivra. The ids are validated with the same
// rules as the file, so a bad answer is refused as a whole and the previous map stays.
func fetchKivraAccounts(ctx context.Context, url string, client *http.Client, token func(context.Context) (string, error)) ([]WIFAccount, error) {
	ctx, cancel := context.WithTimeout(ctx, accountsFetchTimeout)
	defer cancel()
	jwt, err := token(ctx)
	if err != nil {
		return nil, errAccountsFetch
	}
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, url+"/api/agent/v1/claude-accounts", nil)
	if err != nil {
		return nil, errAccountsFetch
	}
	req.Header.Set("Authorization", "Bearer "+jwt)
	resp, err := client.Do(req)
	if err != nil {
		return nil, errAccountsFetch
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		_, _ = io.Copy(io.Discard, io.LimitReader(resp.Body, maxAccountsBody))
		return nil, errAccountsFetch
	}
	var out kivraAccountsResponse
	dec := json.NewDecoder(io.LimitReader(resp.Body, maxAccountsBody))
	dec.DisallowUnknownFields()
	if err := dec.Decode(&out); err != nil {
		return nil, errAccountsFetch
	}
	if out.Accounts == nil {
		return nil, errAccountsFetch
	}
	seen := make(map[string]bool, len(out.Accounts))
	for _, a := range out.Accounts {
		if !validAccountID(a.ID) || seen[a.ID] {
			return nil, errAccountsFetch
		}
		seen[a.ID] = true
		for _, id := range []string{a.FederationRuleID, a.OrganizationID, a.ServiceAccountID, a.WorkspaceID} {
			if id == "" || len(id) > 200 {
				return nil, errAccountsFetch
			}
		}
	}
	return out.Accounts, nil
}

// startAccountPoller re-reads the registry from kivra every [accountsRefreshInterval]. A failed read keeps the
// current map (the file's accounts plus the last good answer), so a kivra outage never drops a route that worked.
// It returns a wait function that stops the poller and waits for it.
func startAccountPoller(
	ctx context.Context,
	url string,
	client *http.Client,
	token func(context.Context) (string, error),
	build func(WIFAccount) Authorizer,
	reg *accountRegistry,
	base map[string]Authorizer,
	logf func(string, ...any),
) func() {
	ctx, cancel := context.WithCancel(ctx)
	var wg sync.WaitGroup
	wg.Add(1)
	go func() {
		defer wg.Done()
		last := -1
		refresh := func() {
			accounts, err := fetchKivraAccounts(ctx, url, client, token)
			if err != nil {
				if last != 0 {
					logf("accounts_refresh=failed")
				}
				return
			}
			next := make(map[string]Authorizer, len(base)+len(accounts))
			for id, a := range base {
				next[id] = a
			}
			for _, account := range accounts {
				next[account.ID] = build(account)
			}
			reg.replace(next)
			if len(next) != last {
				logf("accounts=%d source=kivra", len(next))
				last = len(next)
			}
		}
		refresh()
		t := time.NewTicker(accountsRefreshInterval)
		defer t.Stop()
		for {
			select {
			case <-ctx.Done():
				return
			case <-t.C:
				refresh()
			}
		}
	}()
	return func() {
		cancel()
		wg.Wait()
	}
}
