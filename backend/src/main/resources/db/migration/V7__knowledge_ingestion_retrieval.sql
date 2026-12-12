alter table knowledge_document
    drop constraint knowledge_document_status_valid;

alter table knowledge_document
    add constraint knowledge_document_status_valid
        check (status in ('UPLOADED', 'PROCESSING', 'READY', 'FAILED'));

alter table knowledge_document
    add constraint knowledge_document_ready_has_active_version
        check (status <> 'READY' or active_version_id is not null),
    add constraint knowledge_document_active_status
        check (active_version_id is null or status = 'READY');

alter table knowledge_document_version
    drop constraint knowledge_document_version_status_valid;

alter table knowledge_document_version
    add column embedding_provider varchar(64),
    add column embedding_model varchar(128),
    add column embedding_model_digest varchar(128),
    add column embedding_dimension integer,
    add column embedding_input_strategy varchar(64),
    add column chunk_count integer not null default 0,
    add column failure_code varchar(64),
    add column updated_at timestamptz;

update knowledge_document_version
set updated_at = created_at
where updated_at is null;

alter table knowledge_document_version
    alter column updated_at set not null;

alter table knowledge_document_version
    add constraint knowledge_document_version_status_valid
        check (status in ('UPLOADED', 'PROCESSING', 'READY', 'FAILED')),
    add constraint knowledge_document_version_failure
        check (
            (status = 'FAILED' and failure_code is not null and btrim(failure_code) <> '')
            or (status <> 'FAILED' and failure_code is null)
        ),
    add constraint knowledge_document_version_ready_metadata
        check (
            status <> 'READY'
            or (
                embedding_provider is not null
                and embedding_model is not null
                and embedding_model_digest is not null
                and embedding_dimension = 1024
                and embedding_input_strategy is not null
                and chunk_count between 1 and 256
            )
        ),
    add constraint knowledge_document_version_chunk_count_bounded
        check (chunk_count between 0 and 256);

create function ragent_guard_knowledge_version_content()
returns trigger
language plpgsql
as $$
begin
    if new.document_id <> old.document_id
            or new.version_number <> old.version_number
            or new.content_type <> old.content_type
            or new.byte_size <> old.byte_size
            or new.content_sha256 <> old.content_sha256
            or new.content_bytes <> old.content_bytes
            or new.content_text <> old.content_text
            or new.created_at <> old.created_at then
        raise exception 'Knowledge version content is immutable'
            using errcode = '23514';
    end if;
    return new;
end;
$$;

create trigger knowledge_version_content_immutable
before update on knowledge_document_version
for each row execute function ragent_guard_knowledge_version_content();

create table knowledge_chunk (
    id uuid primary key,
    version_id uuid not null references knowledge_document_version (id) on delete cascade,
    chunk_index integer not null,
    content_text text not null,
    start_offset integer not null,
    end_offset integer not null,
    embedding vector(1024) not null,
    created_at timestamptz not null,
    constraint knowledge_chunk_index_bounded check (chunk_index between 0 and 255),
    constraint knowledge_chunk_text_not_blank check (btrim(content_text) <> ''),
    constraint knowledge_chunk_offsets_valid
        check (start_offset >= 0 and end_offset > start_offset),
    constraint knowledge_chunk_embedding_dimension
        check (vector_dims(embedding) = 1024),
    constraint knowledge_chunk_version_index_unique unique (version_id, chunk_index)
);

create index knowledge_chunk_version_index_idx
    on knowledge_chunk (version_id, chunk_index);
