package main

import (
	"context"
	"net/http"
	"net/http/httptest"
	"testing"
)

func TestFetchKivraAccountsReadsAndValidates(t *testing.T) {
	fixture := `{"accounts":[{"id":"repo-a","federation_rule_id":"fdrl_A","organization_id":"org-a","service_account_id":"svac_A","workspace_id":"wrkspc_A"}]}`
	var gotAuth string
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		gotAuth = r.Header.Get("Authorization")
		if r.URL.Path != "/api/agent/v1/claude-accounts" {
			t.Errorf("path %q", r.URL.Path)
		}
		_, _ = w.Write([]byte(fixture))
	}))
	defer srv.Close()

	accounts, err := fetchKivraAccounts(context.Background(), srv.URL, http.DefaultClient, func(context.Context) (string, error) {
		return "fake-jwt", nil
	})
	if err != nil {
		t.Fatalf("fetch: %v", err)
	}
	if len(accounts) != 1 || accounts[0].ID != "repo-a" || accounts[0].WorkspaceID != "wrkspc_A" {
		t.Fatalf("accounts %+v", accounts)
	}
	if gotAuth != "Bearer fake-jwt" {
		t.Errorf("authorization %q", gotAuth)
	}
}

func TestFetchKivraAccountsRefusesBadAnswers(t *testing.T) {
	for _, tc := range []struct {
		name string
		body string
	}{
		{"unknown field", `{"accounts":[{"id":"repo-a","federation_rule_id":"f","organization_id":"o","service_account_id":"s","workspace_id":"w","extra":1}]}`},
		{"duplicate id", `{"accounts":[{"id":"repo-a","federation_rule_id":"f","organization_id":"o","service_account_id":"s","workspace_id":"w"},{"id":"repo-a","federation_rule_id":"f","organization_id":"o","service_account_id":"s","workspace_id":"w"}]}`},
		{"bad id", `{"accounts":[{"id":"Repo-A","federation_rule_id":"f","organization_id":"o","service_account_id":"s","workspace_id":"w"}]}`},
		{"secret id", `{"accounts":[{"id":"sk-ant-x","federation_rule_id":"f","organization_id":"o","service_account_id":"s","workspace_id":"w"}]}`},
		{"missing wif", `{"accounts":[{"id":"repo-a","federation_rule_id":"f","organization_id":"o","service_account_id":"","workspace_id":"w"}]}`},
		{"not json", `not json`},
		{"empty object", `{}`},
	} {
		t.Run(tc.name, func(t *testing.T) {
			srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
				_, _ = w.Write([]byte(tc.body))
			}))
			defer srv.Close()
			if _, err := fetchKivraAccounts(context.Background(), srv.URL, http.DefaultClient, func(context.Context) (string, error) {
				return "jwt", nil
			}); err == nil {
				t.Fatal("want an error")
			}
		})
	}
}

func TestConfigKivraURL(t *testing.T) {
	base := map[string]string{
		"KIVRA_PROXY_WIF_FEDERATION_RULE_ID": "fdrl_A",
		"KIVRA_PROXY_WIF_ORGANIZATION_ID":    "org",
		"KIVRA_PROXY_WIF_SERVICE_ACCOUNT_ID": "svac_A",
		"KIVRA_PROXY_WIF_WORKSPACE_ID":       "wrkspc_A",
	}
	with := func(extra map[string]string) func(string) string {
		env := map[string]string{}
		for k, v := range base {
			env[k] = v
		}
		for k, v := range extra {
			env[k] = v
		}
		return func(k string) string { return env[k] }
	}
	cfg, err := LoadConfig(with(map[string]string{"KIVRA_PROXY_KIVRA_URL": "https://kivra.example/"}))
	if err != nil {
		t.Fatalf("load: %v", err)
	}
	if cfg.KivraURL != "https://kivra.example" {
		t.Errorf("KivraURL %q", cfg.KivraURL)
	}
	for _, bad := range []string{"ftp://x", "not a url", "https://"} {
		if _, err := LoadConfig(with(map[string]string{"KIVRA_PROXY_KIVRA_URL": bad})); err == nil {
			t.Errorf("%q: want an error", bad)
		}
	}
}

func TestFetchKivraAccountsRefusesNon200AndTokenFailure(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		w.WriteHeader(http.StatusUnauthorized)
	}))
	defer srv.Close()
	token := func(context.Context) (string, error) { return "jwt", nil }
	if _, err := fetchKivraAccounts(context.Background(), srv.URL, http.DefaultClient, token); err == nil {
		t.Fatal("want an error on 401")
	}
	failing := func(context.Context) (string, error) { return "", errAccountsFetch }
	if _, err := fetchKivraAccounts(context.Background(), srv.URL, http.DefaultClient, failing); err == nil {
		t.Fatal("want an error when the token fails")
	}
}
