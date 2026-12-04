package org.financelab.budget;

import org.springframework.stereotype.Component;

@Component
class FxDisplay {
    private final BudgetPeriod period;

    FxDisplay(BudgetPeriod period) {
        this.period = period;
    }

    public String source(String source) {
        return switch (source) {
            case null -> "";
            case "Ручной курс" -> InterfaceLanguage.text("fx.manual-rate");
            case "ЦБ РФ" -> InterfaceLanguage.text("fx.cbr");
            case "Синтетические данные ЦБ РФ" -> InterfaceLanguage.text("fx.synthetic-cbr");
            default -> source;
        };
    }

    public String rate(ExchangeRates.Rate rate) {
        return rate.rublesPerUnit().stripTrailingZeros().toPlainString() + " ₽ · " + source(rate.source())
                + " · " + period.date(rate.effectiveDate());
    }
}
