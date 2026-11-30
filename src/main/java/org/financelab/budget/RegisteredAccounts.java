package org.financelab.budget;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.crypto.factory.PasswordEncoderFactories;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

@Service
class RegisteredAccounts {
    static final String PRIVACY_NOTICE = "2026-11-30";
    private final JdbcClient jdbc;
    private final SecureRandom random = new SecureRandom();
    private final PasswordEncoder passwords =
            PasswordEncoderFactories.createDelegatingPasswordEncoder();

    RegisteredAccounts(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    Optional<Identity> find(String username) {
        return jdbc.sql("""
                SELECT owner, username, password_hash, session_version
                  FROM registered_account WHERE username = ?
                """)
                .param(normalize(username))
                .query((row, index) -> new Identity(row.getString("owner"), row.getString("username"),
                        row.getString("password_hash"), row.getLong("session_version")))
                .optional();
    }

    Optional<String> register(String username, String password) {
        String code = newCode();
        int inserted = jdbc.sql("""
                INSERT INTO registered_account (owner, username, password_hash, recovery_hash, privacy_notice)
                VALUES (?, ?, ?, ?, ?) ON CONFLICT(username) DO NOTHING
                """)
                .params(UUID.randomUUID().toString(), normalize(username), passwords.encode(password),
                        digest(code), PRIVACY_NOTICE)
                .update();
        return inserted == 1 ? Optional.of(code) : Optional.empty();
    }

    Optional<String> recover(String code, String password) {
        String previousHash = digest(code);
        if (jdbc.sql("SELECT 1 FROM registered_account WHERE recovery_hash = ?")
                .param(previousHash).query(Integer.class).optional().isEmpty()) {
            return Optional.empty();
        }
        String replacement = newCode();
        // Comparing and replacing the digest in one statement allows only one concurrent redemption.
        int updated = jdbc.sql("""
                UPDATE registered_account
                   SET password_hash = ?, recovery_hash = ?, session_version = session_version + 1
                 WHERE recovery_hash = ?
                """)
                .params(passwords.encode(password), digest(replacement), previousHash)
                .update();
        return updated == 1 ? Optional.of(replacement) : Optional.empty();
    }

    boolean current(Identity identity) {
        return jdbc.sql("SELECT 1 FROM registered_account WHERE owner = ? AND session_version = ?")
                .params(identity.owner(), identity.sessionVersion())
                .query(Integer.class).optional().isPresent();
    }

    static boolean validPassword(String password) {
        return password.length() >= 12 && password.getBytes(StandardCharsets.UTF_8).length <= 72;
    }

    static String normalize(String username) {
        return username.toLowerCase(Locale.ROOT);
    }

    private String newCode() {
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static String digest(String code) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(code.getBytes(StandardCharsets.US_ASCII)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    static final class Identity extends User {
        private final String owner;
        private final long sessionVersion;

        Identity(String owner, String username, String hash, long sessionVersion) {
            super(username, hash, AuthorityUtils.createAuthorityList("ROLE_OWNER"));
            this.owner = owner;
            this.sessionVersion = sessionVersion;
        }

        String owner() {
            return owner;
        }

        long sessionVersion() {
            return sessionVersion;
        }
    }
}
