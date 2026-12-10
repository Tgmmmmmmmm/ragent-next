alter table chat_run add column instance_id uuid;

update chat_run
set instance_id = '00000000-0000-0000-0000-000000000000'
where instance_id is null;

alter table chat_run alter column instance_id set not null;

create index chat_run_instance_active_idx
    on chat_run (instance_id, worker_exited_at, recovered_at);
