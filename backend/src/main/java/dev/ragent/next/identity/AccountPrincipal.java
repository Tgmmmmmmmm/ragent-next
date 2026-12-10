package dev.ragent.next.identity;

import java.util.Collection;
import java.util.List;
import java.util.UUID;

import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.userdetails.UserDetails;

public final class AccountPrincipal implements UserDetails {

	private static final long serialVersionUID = 1L;
	private static final List<GrantedAuthority> AUTHORITIES = List.of(new SimpleGrantedAuthority("ROLE_USER"));

	private final UUID id;
	private final String username;
	private final String password;
	private final boolean enabled;
	private final int sessionVersion;

	public AccountPrincipal(UUID id, String username, String password, boolean enabled,
			int sessionVersion) {
		this.id = id;
		this.username = username;
		this.password = password;
		this.enabled = enabled;
		this.sessionVersion = sessionVersion;
	}

	public UUID id() {
		return id;
	}

	public int sessionVersion() {
		return sessionVersion;
	}

	@Override
	public Collection<? extends GrantedAuthority> getAuthorities() {
		return AUTHORITIES;
	}

	@Override
	public String getPassword() {
		return password;
	}

	@Override
	public String getUsername() {
		return username;
	}

	@Override
	public boolean isEnabled() {
		return enabled;
	}

}
