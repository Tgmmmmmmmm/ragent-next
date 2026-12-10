create table account (
    id uuid primary key,
    username varchar(64) not null,
    password_hash varchar(100) not null,
    enabled boolean not null,
    session_version integer not null default 0,
    created_at timestamptz not null,
    updated_at timestamptz not null,
    constraint account_username_unique unique (username),
    constraint account_session_version_nonnegative check (session_version >= 0)
);

create table conversation (
    id uuid primary key,
    account_id uuid not null references account (id),
    title varchar(200),
    history_code_points integer not null default 0,
    created_at timestamptz not null,
    updated_at timestamptz not null,
    deleted_at timestamptz,
    constraint conversation_history_nonnegative check (history_code_points >= 0),
    constraint conversation_title_bounded check (title is null or char_length(title) between 1 and 200),
    constraint conversation_id_account_unique unique (id, account_id)
);

create index conversation_account_updated_idx
    on conversation (account_id, updated_at desc)
    where deleted_at is null;

create table chat_run (
    id uuid primary key,
    conversation_id uuid not null references conversation (id),
    account_id uuid not null references account (id),
    account_version integer not null,
    request_fingerprint char(64) not null,
    status varchar(16) not null,
    failure_code varchar(64),
    started_at timestamptz not null,
    ended_at timestamptz,
    worker_exited_at timestamptz,
    recovered_at timestamptz,
    constraint chat_run_conversation_owner_fk
        foreign key (conversation_id, account_id) references conversation (id, account_id),
    constraint chat_run_conversation_id_unique unique (conversation_id, id),
    constraint chat_run_account_version_nonnegative check (account_version >= 0),
    constraint chat_run_status_valid check (status in ('RUNNING', 'SUCCEEDED', 'CANCELLED', 'FAILED')),
    constraint chat_run_terminal_fields check (
        (status = 'RUNNING' and ended_at is null and failure_code is null)
        or (status <> 'RUNNING' and ended_at is not null)
    ),
    constraint chat_run_recovery_terminal check (recovered_at is null or status <> 'RUNNING'),
    constraint chat_run_fingerprint_hex check (request_fingerprint ~ '^[0-9a-f]{64}$')
);

create index chat_run_conversation_status_idx on chat_run (conversation_id, status);
create index chat_run_conversation_worker_idx on chat_run (conversation_id, worker_exited_at);

create table chat_turn (
    id bigserial primary key,
    conversation_id uuid not null references conversation (id),
    run_id uuid not null unique,
    sequence integer not null,
    user_message text not null,
    assistant_message text not null,
    created_at timestamptz not null,
    constraint chat_turn_sequence_positive check (sequence >= 1),
    constraint chat_turn_text_not_empty check (
        char_length(user_message) > 0 and char_length(assistant_message) > 0
    ),
    constraint chat_turn_run_conversation_fk
        foreign key (conversation_id, run_id) references chat_run (conversation_id, id),
    constraint chat_turn_conversation_sequence_unique unique (conversation_id, sequence)
);

create index chat_turn_conversation_sequence_idx on chat_turn (conversation_id, sequence);
