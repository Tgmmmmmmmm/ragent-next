create table live_grant (
    id uuid primary key,
    grant_key varchar(80) not null,
    environment varchar(32) not null,
    provider varchar(64) not null,
    model varchar(128) not null,
    data_policy varchar(64) not null,
    state varchar(16) not null,
    valid_from timestamptz not null,
    expires_at timestamptz not null,
    max_calls integer not null,
    max_input_tokens_per_call integer not null,
    max_output_tokens_per_call integer not null,
    max_cost_usd numeric(18, 12) not null,
    input_usd_per_token numeric(18, 12) not null,
    output_usd_per_token numeric(18, 12) not null,
    created_at timestamptz not null,
    updated_at timestamptz not null,
    constraint live_grant_key_unique unique (grant_key),
    constraint live_grant_environment_valid
        check (environment in ('STUB_SYNTHETIC', 'PRODUCT')),
    constraint live_grant_state_valid
        check (state in ('ACTIVE', 'REVOKED', 'FROZEN')),
    constraint live_grant_data_policy_valid
        check (data_policy in ('SYNTHETIC_ONLY')),
    constraint live_grant_window_valid check (expires_at > valid_from),
    constraint live_grant_calls_positive check (max_calls > 0),
    constraint live_grant_input_tokens_positive check (max_input_tokens_per_call > 0),
    constraint live_grant_output_tokens_positive check (max_output_tokens_per_call > 0),
    constraint live_grant_cost_positive check (max_cost_usd > 0),
    constraint live_grant_rates_nonnegative
        check (input_usd_per_token >= 0 and output_usd_per_token >= 0)
);

create table model_attempt (
    id uuid primary key,
    run_id uuid not null unique references chat_run (id),
    grant_id uuid references live_grant (id),
    mode varchar(16) not null,
    provider varchar(64) not null,
    model varchar(128) not null,
    dispatch_state varchar(24) not null,
    possible_dispatch_at timestamptz not null,
    dispatch_started_at timestamptz,
    provider_result varchar(16),
    provider_failure_code varchar(64),
    usage_state varchar(20) not null,
    cost_state varchar(20) not null,
    reserved_input_tokens bigint not null,
    reserved_output_tokens integer not null,
    reserved_cost_usd numeric(18, 12) not null,
    input_tokens bigint,
    output_tokens integer,
    actual_cost_usd numeric(18, 12),
    input_usd_per_token numeric(18, 12) not null,
    output_usd_per_token numeric(18, 12) not null,
    created_at timestamptz not null,
    updated_at timestamptz not null,
    settled_at timestamptz,
    constraint model_attempt_mode_valid check (mode in ('FAKE', 'STUB', 'LIVE')),
    constraint model_attempt_dispatch_state_valid
        check (dispatch_state in ('POSSIBLY_DISPATCHED', 'STARTED', 'FINISHED')),
    constraint model_attempt_provider_result_valid
        check (provider_result is null
            or provider_result in ('SUCCEEDED', 'REJECTED', 'FAILED', 'UNKNOWN')),
    constraint model_attempt_usage_state_valid
        check (usage_state in ('UNKNOWN', 'KNOWN', 'NOT_APPLICABLE')),
    constraint model_attempt_cost_state_valid
        check (cost_state in ('UNKNOWN', 'KNOWN', 'NOT_APPLICABLE')),
    constraint model_attempt_reservation_nonnegative
        check (reserved_input_tokens >= 0
            and reserved_output_tokens >= 0
            and reserved_cost_usd >= 0),
    constraint model_attempt_usage_nonnegative
        check ((input_tokens is null or input_tokens >= 0)
            and (output_tokens is null or output_tokens >= 0)
            and (actual_cost_usd is null or actual_cost_usd >= 0)),
    constraint model_attempt_rates_nonnegative
        check (input_usd_per_token >= 0 and output_usd_per_token >= 0),
    constraint model_attempt_fake_reservation
        check (grant_id is not null
            or (mode = 'FAKE'
                and usage_state = 'NOT_APPLICABLE'
                and cost_state = 'NOT_APPLICABLE'
                and reserved_input_tokens = 0
                and reserved_output_tokens = 0
                and reserved_cost_usd = 0
                and input_usd_per_token = 0
                and output_usd_per_token = 0)),
    constraint model_attempt_budgeted_grant
        check (grant_id is null or mode in ('STUB', 'LIVE')),
    constraint model_attempt_known_usage_fields
        check (usage_state <> 'KNOWN'
            or (input_tokens is not null
                and output_tokens is not null
                and actual_cost_usd is not null
                and cost_state = 'KNOWN'
                and settled_at is not null)),
    constraint model_attempt_settled_result
        check (settled_at is null
            or (provider_result is not null
                and (cost_state in ('KNOWN', 'UNKNOWN', 'NOT_APPLICABLE'))))
);

create index model_attempt_grant_idx on model_attempt (grant_id);
