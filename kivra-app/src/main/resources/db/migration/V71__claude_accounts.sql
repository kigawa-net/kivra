-- Named Claude accounts (ADR 0010 追補 9). Only the non-secret WIF ids are stored: the credentials stay in the proxy.
-- A project's account (V63) must be one of these (or the environment seed). The proxy fetches this list to route /anthropic/<id>.
CREATE TABLE claude_accounts (
    account_id          VARCHAR(63)  NOT NULL,
    label               VARCHAR(100) NOT NULL,
    federation_rule_id  VARCHAR(200) NOT NULL,
    organization_id     VARCHAR(100) NOT NULL,
    service_account_id  VARCHAR(200) NOT NULL,
    workspace_id        VARCHAR(200) NOT NULL,
    created_at          DATETIME(6)  NOT NULL,
    PRIMARY KEY (account_id),
    CONSTRAINT ck_claude_accounts_id CHECK (
        account_id REGEXP '(?-i)^[a-z0-9]' AND account_id NOT REGEXP '(?-i)[^a-z0-9-]'
    )
);
