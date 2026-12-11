alter table live_grant
    add column revoked_at timestamptz;

update live_grant
set revoked_at = updated_at
where state = 'REVOKED';

create function ragent_guard_live_grant_revocation()
returns trigger
language plpgsql
as $$
begin
    if tg_op = 'UPDATE'
            and (old.state = 'REVOKED' or old.revoked_at is not null) then
        raise exception 'A revoked live grant is terminal and cannot be updated'
            using errcode = '23514';
    end if;

    if new.state = 'REVOKED' then
        new.revoked_at := coalesce(new.revoked_at, clock_timestamp());
    elsif new.revoked_at is not null then
        raise exception 'revoked_at requires the REVOKED grant state'
            using errcode = '23514';
    end if;

    return new;
end;
$$;

create trigger live_grant_revocation_guard
before insert or update on live_grant
for each row execute function ragent_guard_live_grant_revocation();

alter table live_grant
    add constraint live_grant_revocation_fact
        check ((state = 'REVOKED') = (revoked_at is not null));
