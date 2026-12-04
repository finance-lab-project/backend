package org.financelab.budget;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.MathContext;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.ResolverStyle;
import java.util.LinkedHashMap;
import java.util.Map;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import org.springframework.stereotype.Component;
import org.w3c.dom.Element;
import org.xml.sax.SAXException;

@Component
class CbrRateProvider {
    private static final DateTimeFormatter CBR_DATE = DateTimeFormatter.ofPattern("dd.MM.uuuu").withResolverStyle(ResolverStyle.STRICT);
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(4)).build();

    ExchangeRates.Publication fetch(LocalDate date)
            throws IOException, InterruptedException, SAXException, ParserConfigurationException {
        String requested = date.format(DateTimeFormatter.ofPattern("dd/MM/uuuu"));
        var request = HttpRequest.newBuilder(URI.create("https://www.cbr.ru/scripts/XML_daily.asp?date_req=" + requested))
                .timeout(Duration.ofSeconds(6)).build();
        var response = http.send(request, HttpResponse.BodyHandlers.ofByteArray());
        if (response.statusCode() != 200) throw new IOException("CBR HTTP " + response.statusCode());
        return parse(response.body());
    }

    static ExchangeRates.Publication parse(byte[] xml) throws IOException, SAXException, ParserConfigurationException {
        var factory = DocumentBuilderFactory.newInstance();
        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        var root = factory.newDocumentBuilder().parse(new ByteArrayInputStream(xml)).getDocumentElement();
        LocalDate date = LocalDate.parse(root.getAttribute("Date"), CBR_DATE);
        Map<String, BigDecimal> values = new LinkedHashMap<>();
        var rates = root.getElementsByTagName("Valute");
        for (int i = 0; i < rates.getLength(); i++) {
            var rate = (Element) rates.item(i);
            String currency = child(rate, "CharCode");
            if (!ExchangeRates.FOREIGN.contains(currency)) continue;
            BigDecimal nominal = ExchangeRates.decimal(child(rate, "Nominal"), 0);
            BigDecimal value = ExchangeRates.decimal(child(rate, "Value"), 12);
            if (nominal.signum() == 0 || value.signum() == 0) throw new IOException("Invalid CBR rate");
            values.put(currency, value.divide(nominal, MathContext.DECIMAL128));
        }
        if (values.size() != ExchangeRates.FOREIGN.size()) throw new IOException("Missing CBR rates");
        return new ExchangeRates.Publication(date, values.get("USD"), values.get("EUR"));
    }

    private static String child(Element node, String tag) {
        return node.getElementsByTagName(tag).item(0).getTextContent();
    }
}
