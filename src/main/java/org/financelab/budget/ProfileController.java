package org.financelab.budget;

import java.security.Principal;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;

@Controller
class ProfileController {
    @GetMapping("/profile")
    String profile(Principal owner, Model model) {
        model.addAttribute("username", owner.getName());
        return "profile";
    }
}
