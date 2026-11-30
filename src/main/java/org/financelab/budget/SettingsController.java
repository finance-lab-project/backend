package org.financelab.budget;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.security.Principal;
import java.time.YearMonth;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseBody;
import org.springframework.web.servlet.support.RequestContextUtils;
import tools.jackson.databind.ObjectMapper;

@Controller
@RequestMapping("/settings")
class SettingsController {
    private final PlanStore plans;
    private final BudgetPeriod period;
    private final ObjectMapper json;

    SettingsController(PlanStore plans, BudgetPeriod period, ObjectMapper json) {
        this.plans = plans;
        this.period = period;
        this.json = json;
    }

    @GetMapping
    String settings(Principal owner, Model model) {
        YearMonth month = period.current();
        PlanStore.Settings saved = plans.read(PilotIdentity.ownerId(owner), month);
        model.addAttribute("previewJson", json.writeValueAsString(PlanCalculator.evaluate(saved.draft())));
        model.addAttribute("revision", saved.revision());
        model.addAttribute("period", month.toString());
        model.addAttribute("reportYear", month.getYear());
        model.addAttribute("title", BudgetPeriod.title(month));
        return "settings";
    }

    @PostMapping("/preview")
    @ResponseBody
    PlanCalculator.Preview preview(@RequestBody PlanDraft draft) {
        return PlanCalculator.evaluate(draft);
    }

    record Save(String period, long revision, PlanDraft draft) {}

    @PostMapping
    @ResponseBody
    ResponseEntity<?> save(Principal principal, @RequestBody Save form,
                           HttpServletRequest request, HttpServletResponse response) {
        if (form.draft() == null) throw new IllegalArgumentException(InterfaceLanguage.text("ui.check-the-plan-settings-fields"));
        String owner = PilotIdentity.ownerId(principal);
        YearMonth month = period.current();
        PlanStore.Settings saved = plans.read(owner, month);
        if (!month.toString().equals(form.period()) || saved.revision() != form.revision()) return conflict();

        var rows = form.draft().rows();
        var existing = saved.draft().rows();
        if (rows.size() < existing.size()) throw new IllegalArgumentException(InterfaceLanguage.text("ui.keep-the-saved-categories-in"));
        for (int i = 0; i < rows.size(); i++) {
            var row = rows.get(i);
            String expected = i < existing.size() ? existing.get(i).code() : "";
            if (!expected.equals(row.code())) throw new IllegalArgumentException(InterfaceLanguage.text("ui.invalid-category-or-addition-order"));
            if (row.name().isBlank()) throw new IllegalArgumentException(InterfaceLanguage.text("ui.enter-a-name-for-each"));
        }
        var plan = PlanCalculator.evaluate(form.draft());
        if (plan.error() != null) throw new IllegalArgumentException(plan.error());
        if (!plans.save(owner, month, form.revision(), plan)) return conflict();
        RequestContextUtils.getOutputFlashMap(request).put("saved", true);
        RequestContextUtils.saveOutputFlashMap(request.getContextPath() + "/months/" + month, request, response);
        return ResponseEntity.noContent().build();
    }

    private ResponseEntity<?> conflict() {
        return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("error",
                InterfaceLanguage.text("settings.conflict")));
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    @ResponseBody
    ResponseEntity<?> malformed() {
        return ResponseEntity.badRequest().body(Map.of("error", InterfaceLanguage.text("ui.check-the-plan-settings-fields")));
    }

    @ExceptionHandler(IllegalArgumentException.class)
    @ResponseBody
    ResponseEntity<?> invalid(IllegalArgumentException invalid) {
        return ResponseEntity.unprocessableContent().body(Map.of("error", invalid.getMessage()));
    }
}
