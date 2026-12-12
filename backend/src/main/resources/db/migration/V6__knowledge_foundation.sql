create extension if not exists vector;

create table knowledge_base (
    id uuid primary key,
    account_id uuid not null references account (id),
    name varchar(200) not null,
    created_at timestamptz not null,
    updated_at timestamptz not null,
    constraint knowledge_base_name_not_blank check (btrim(name) <> ''),
    constraint knowledge_base_id_account_unique unique (id, account_id)
);

create index knowledge_base_account_updated_idx
    on knowledge_base (account_id, updated_at desc);

create table knowledge_document (
    id uuid primary key,
    knowledge_base_id uuid not null,
    account_id uuid not null,
    filename varchar(255) not null,
    status varchar(16) not null,
    active_version_id uuid,
    created_at timestamptz not null,
    updated_at timestamptz not null,
    constraint knowledge_document_kb_owner_fk
        foreign key (knowledge_base_id, account_id)
        references knowledge_base (id, account_id) on delete cascade,
    constraint knowledge_document_id_account_unique unique (id, account_id),
    constraint knowledge_document_status_valid check (status in ('UPLOADED')),
    constraint knowledge_document_filename_not_blank check (btrim(filename) <> '')
);

create index knowledge_document_kb_created_idx
    on knowledge_document (knowledge_base_id, created_at desc, id);
create index knowledge_document_account_idx
    on knowledge_document (account_id);

create table knowledge_document_version (
    id uuid primary key,
    document_id uuid not null references knowledge_document (id) on delete cascade,
    version_number integer not null,
    content_type varchar(64) not null,
    byte_size integer not null,
    content_sha256 varchar(64) not null,
    content_bytes bytea not null,
    content_text text not null,
    status varchar(16) not null,
    created_at timestamptz not null,
    constraint knowledge_document_version_number_bounded
        check (version_number between 1 and 10),
    constraint knowledge_document_version_content_type_valid
        check (content_type in ('text/plain', 'text/markdown')),
    constraint knowledge_document_version_byte_size_bounded
        check (byte_size between 1 and 65536),
    constraint knowledge_document_version_byte_length
        check (octet_length(content_bytes) = byte_size),
    constraint knowledge_document_version_sha256_hex
        check (content_sha256 ~ '^[0-9a-f]{64}$'),
    constraint knowledge_document_version_status_valid check (status in ('UPLOADED')),
    constraint knowledge_document_version_document_number_unique
        unique (document_id, version_number),
    constraint knowledge_document_version_id_document_unique
        unique (id, document_id)
);

create index knowledge_document_version_document_idx
    on knowledge_document_version (document_id, version_number desc);

alter table knowledge_document
    add constraint knowledge_document_active_version_fk
    foreign key (active_version_id, id)
    references knowledge_document_version (id, document_id)
    deferrable initially deferred;
