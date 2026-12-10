alter table conversation
    add column mode varchar(16) not null default 'FAKE';

alter table conversation
    add constraint conversation_mode_valid
    check (mode in ('FAKE', 'STUB', 'LIVE'));

create index conversation_account_mode_updated_idx
    on conversation (account_id, mode, updated_at desc)
    where deleted_at is null;

alter table live_grant
    drop constraint live_grant_data_policy_valid;

alter table live_grant
    add constraint live_grant_data_policy_valid
    check (data_policy in ('SYNTHETIC_ONLY', 'PRODUCT_NON_SENSITIVE'));

alter table live_grant
    add column deadline_ms bigint,
    add column budget_scope varchar(80),
    add column rate_source varchar(512),
    add column rate_verified_on date,
    add column cache_hit_input_usd_per_token numeric(18, 12),
    add column cache_miss_input_usd_per_token numeric(18, 12),
    add column state_reason varchar(200);

update live_grant
set deadline_ms = 30000,
    budget_scope = case
        when environment = 'PRODUCT' then 'product-global'
        else grant_key
    end,
    cache_hit_input_usd_per_token = input_usd_per_token,
    cache_miss_input_usd_per_token = input_usd_per_token;

alter table live_grant
    alter column deadline_ms set not null,
    alter column budget_scope set not null,
    alter column cache_hit_input_usd_per_token set not null,
    alter column cache_miss_input_usd_per_token set not null;

alter table live_grant
    add constraint live_grant_deadline_valid check (deadline_ms > 0),
    add constraint live_grant_budget_scope_not_blank check (btrim(budget_scope) <> ''),
    add constraint live_grant_product_budget_scope
        check (environment <> 'PRODUCT' or budget_scope = 'product-global'),
    add constraint live_grant_cache_rates_nonnegative
        check (cache_hit_input_usd_per_token >= 0
            and cache_miss_input_usd_per_token >= 0),
    add constraint live_grant_environment_policy
        check (
            (environment = 'STUB_SYNTHETIC' and data_policy = 'SYNTHETIC_ONLY')
            or (environment = 'PRODUCT' and data_policy = 'PRODUCT_NON_SENSITIVE')
        ),
    add constraint live_grant_product_rate_snapshot
        check (
            environment <> 'PRODUCT'
            or (rate_source is not null
                and btrim(rate_source) <> ''
                and rate_verified_on is not null)
        );

create index live_grant_budget_scope_idx
    on live_grant (environment, budget_scope);

create unique index live_grant_one_active_product_idx
    on live_grant (environment)
    where environment = 'PRODUCT' and state = 'ACTIVE';

create table product_budget_guard (
    id smallint primary key,
    state varchar(16) not null,
    state_reason varchar(500),
    review_note varchar(500),
    reviewed_at timestamptz,
    updated_at timestamptz not null,
    constraint product_budget_guard_singleton check (id = 1),
    constraint product_budget_guard_state_valid check (state in ('NORMAL', 'FROZEN')),
    constraint product_budget_guard_review_metadata
        check (
            (review_note is null and reviewed_at is null)
            or (review_note is not null and btrim(review_note) <> '' and reviewed_at is not null)
        )
);

insert into product_budget_guard (id, state, updated_at)
values (1, 'NORMAL', now());

alter table model_attempt
    add column cached_input_tokens bigint,
    add column cache_hit_input_usd_per_token numeric(18, 12),
    add column cache_miss_input_usd_per_token numeric(18, 12),
    add column resolution_state varchar(32) not null default 'NONE',
    add column resolution_note varchar(500),
    add column resolved_at timestamptz,
    add column anomaly_state varchar(16) not null default 'NONE',
    add column anomaly_note varchar(500),
    add column anomaly_resolved_at timestamptz;

alter table model_attempt
    drop constraint model_attempt_provider_result_valid;

alter table model_attempt
    add constraint model_attempt_provider_result_valid
        check (provider_result is null
            or provider_result in ('SUCCEEDED', 'REJECTED', 'FAILED', 'UNKNOWN', 'USAGE_ANOMALY'));

update model_attempt
set cache_hit_input_usd_per_token = input_usd_per_token,
    cache_miss_input_usd_per_token = input_usd_per_token;

alter table model_attempt
    alter column cache_hit_input_usd_per_token set not null,
    alter column cache_miss_input_usd_per_token set not null;

alter table model_attempt
    add constraint model_attempt_cached_input_nonnegative
        check (cached_input_tokens is null or cached_input_tokens >= 0),
    add constraint model_attempt_cache_rates_nonnegative
        check (cache_hit_input_usd_per_token >= 0
            and cache_miss_input_usd_per_token >= 0),
    add constraint model_attempt_cached_input_bounded
        check (cached_input_tokens is null
            or input_tokens is null
            or cached_input_tokens <= input_tokens),
    add constraint model_attempt_resolution_valid
        check (resolution_state in ('NONE', 'KNOWN_USAGE', 'RELEASED_BY_EVIDENCE')),
    add constraint model_attempt_resolution_metadata
        check (
            resolution_state = 'NONE'
            or (resolution_note is not null
                and btrim(resolution_note) <> ''
                and resolved_at is not null)
        ),
    add constraint model_attempt_anomaly_valid
        check (anomaly_state in ('NONE', 'UNRESOLVED', 'RESOLVED')),
    add constraint model_attempt_anomaly_metadata
        check (
            anomaly_state <> 'RESOLVED'
            or (anomaly_note is not null
                and btrim(anomaly_note) <> ''
                and anomaly_resolved_at is not null)
        );

create index model_attempt_unresolved_product_anomaly_idx
    on model_attempt (anomaly_state)
    where anomaly_state = 'UNRESOLVED';
