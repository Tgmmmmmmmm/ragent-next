alter table conversation
    add column purpose varchar(8) not null default 'CHAT',
    add column knowledge_base_id uuid;

alter table live_grant
    add column rag_allowed boolean not null default false;

alter table conversation
    add constraint conversation_purpose_valid check (purpose in ('CHAT', 'RAG')),
    add constraint conversation_purpose_binding check (
        (purpose = 'CHAT' and knowledge_base_id is null)
        or purpose = 'RAG'
    ),
    add constraint conversation_knowledge_owner_fk
        foreign key (knowledge_base_id, account_id)
        references knowledge_base (id, account_id)
        on delete set null (knowledge_base_id);

create index conversation_knowledge_base_idx
    on conversation (knowledge_base_id)
    where knowledge_base_id is not null;

create table chat_turn_citation (
    turn_id bigint not null references chat_turn (id) on delete cascade,
    citation_index integer not null,
    document_id uuid not null,
    version_id uuid not null,
    chunk_id uuid not null,
    filename varchar(255) not null,
    start_offset integer not null,
    end_offset integer not null,
    evidence_text text not null,
    primary key (turn_id, citation_index),
    constraint chat_turn_citation_index_bounded
        check (citation_index between 1 and 5),
    constraint chat_turn_citation_offsets_valid
        check (start_offset >= 0 and end_offset > start_offset),
    constraint chat_turn_citation_text_not_blank
        check (btrim(evidence_text) <> '')
);

create index chat_turn_citation_document_idx
    on chat_turn_citation (document_id);
