package org.financelab.budget;

import java.security.Principal;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.userdetails.User;

final class PilotIdentity extends User {
    static final String LEGACY_LOGIN = "pilot-owner";
    static final String ID = "a9f01ea2-0e3c-4b93-a8a0-7e4a95cf4776";

    PilotIdentity(String username, String password) {
        super(username, password, AuthorityUtils.createAuthorityList("ROLE_OWNER"));
    }

    static String ownerId(Principal principal) {
        if (principal instanceof Authentication authentication) {
            if (authentication.getPrincipal() instanceof PilotIdentity) {
                return ID;
            }
            if (authentication.getPrincipal() instanceof RegisteredAccounts.Identity account) {
                return account.owner();
            }
        }
        return principal.getName();
    }
}
