package org.financelab.budget;

import java.util.Optional;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.server.ResponseStatusException;

@Controller
class AccountController {
    private final RegisteredAccounts accounts;
    private final UserDetailsService users;
    private final boolean registrationEnabled;

    AccountController(RegisteredAccounts accounts, UserDetailsService users,
                      @Value("${budget.registration-enabled:false}") boolean registrationEnabled) {
        this.accounts = accounts;
        this.users = users;
        this.registrationEnabled = registrationEnabled;
    }

    @GetMapping("/login")
    String login(Model model) {
        model.addAttribute("registrationEnabled", registrationEnabled);
        return "login";
    }

    @GetMapping("/register")
    String registration(Model model) {
        requireRegistration();
        model.addAttribute("privacyVersion", RegisteredAccounts.PRIVACY_NOTICE);
        return "register";
    }

    @PostMapping("/register")
    String register(@RequestParam(defaultValue = "") String username,
                    @RequestParam(defaultValue = "") String password,
                    @RequestParam(defaultValue = "") String privacyNotice, Model model) {
        requireRegistration();
        model.addAttribute("privacyVersion", RegisteredAccounts.PRIVACY_NOTICE);
        if (!RegisteredAccounts.PRIVACY_NOTICE.equals(privacyNotice)) {
            model.addAttribute("accountError", "Подтвердите ознакомление с политикой обработки данных.");
        } else if (!username.matches("[a-zA-Z0-9][a-zA-Z0-9._-]{2,63}")) {
            model.addAttribute("accountError", "Введите имя пользователя из 3–64 допустимых символов.");
        } else if (!RegisteredAccounts.validPassword(password)) {
            model.addAttribute("accountError", "Пароль должен содержать от 12 символов и занимать не более 72 байт.");
        } else {
            Optional<String> code = usernameTaken(username) ? Optional.empty() : accounts.register(username, password);
            code.ifPresent(value -> model.addAttribute("recoveryCode", value));
            if (code.isEmpty()) {
                model.addAttribute("accountError", "Это имя пользователя недоступно.");
            }
        }
        return "register";
    }

    @GetMapping("/recover")
    String recovery() {
        return "recover";
    }

    @PostMapping("/recover")
    String recover(@RequestParam(defaultValue = "") String code,
                   @RequestParam(defaultValue = "") String password, Model model) {
        if (!RegisteredAccounts.validPassword(password)) {
            model.addAttribute("accountError", "Пароль должен содержать от 12 символов и занимать не более 72 байт.");
        } else {
            String submittedCode = code.strip();
            Optional<String> replacement = submittedCode.matches("[A-Za-z0-9_-]{43}")
                    ? accounts.recover(submittedCode, password) : Optional.empty();
            replacement.ifPresent(value -> model.addAttribute("recoveryCode", value));
            if (replacement.isEmpty()) {
                model.addAttribute("accountError", "Код восстановления недействителен или уже использован.");
            }
        }
        return "recover";
    }

    private void requireRegistration() {
        if (!registrationEnabled) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
    }

    private boolean usernameTaken(String username) {
        try {
            users.loadUserByUsername(username);
            return true;
        } catch (UsernameNotFoundException available) {
            return false;
        }
    }
}
