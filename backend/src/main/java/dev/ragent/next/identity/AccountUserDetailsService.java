package dev.ragent.next.identity;

import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.stereotype.Service;

@Service
public class AccountUserDetailsService implements UserDetailsService {

	private final AccountRepository accounts;

	public AccountUserDetailsService(AccountRepository accounts) {
		this.accounts = accounts;
	}

	@Override
	public UserDetails loadUserByUsername(String username) throws UsernameNotFoundException {
		return accounts.findByUsername(username)
			.map(account -> new AccountPrincipal(account.id(), account.username(), account.passwordHash(),
					account.enabled(), account.sessionVersion()))
			.orElseThrow(() -> new UsernameNotFoundException("Unknown account"));
	}

}
