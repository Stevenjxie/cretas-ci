package com.cretas.aims.dto.smartbi;

import com.fasterxml.jackson.annotation.JsonAnySetter;
import com.fasterxml.jackson.annotation.JsonAutoDetect;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.NotNull;
import lombok.Data;
import org.hibernate.validator.constraints.CodePointLength;

import java.io.IOException;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;

/** The selected chart point and optional comparison period for a new business question. */
@Data
@JsonInclude(JsonInclude.Include.NON_NULL)
@JsonAutoDetect(isGetterVisibility = JsonAutoDetect.Visibility.NONE)
public class FactoryAnalysisPointFocus {

    public enum Metric {
        good, defect_rate;

        @JsonCreator
        public static Metric fromWire(String value) {
            return switch (value) {
                case "good" -> good;
                case "defect_rate" -> defect_rate;
                default -> throw new IllegalArgumentException("unsupported factory analysis point metric");
            };
        }
    }

    @NotNull
    private Metric metric;

    @NotNull
    @JsonFormat(shape = JsonFormat.Shape.STRING)
    @JsonDeserialize(using = PointDateDeserializer.class)
    private LocalDate date;

    @NotNull
    @CodePointLength(min = 1, max = 200)
    private String process;

    @NotNull
    @CodePointLength(min = 1, max = 40)
    private String unit;

    @NotNull
    private BigDecimal value;

    @JsonFormat(shape = JsonFormat.Shape.STRING)
    @JsonDeserialize(using = PointDateDeserializer.class)
    private LocalDate comparisonStart;

    @JsonFormat(shape = JsonFormat.Shape.STRING)
    @JsonDeserialize(using = PointDateDeserializer.class)
    private LocalDate comparisonEnd;

    @JsonAnySetter
    public void rejectUnknownField(String name, Object value) {
        throw new IllegalArgumentException("unsupported factory analysis point field: " + name);
    }

    @AssertTrue(message = "图表点数值最多为 24 位十进制数字")
    public boolean isValuePrecisionValid() {
        if (value == null || value.signum() == 0) return true;
        if ((long) value.precision() - value.scale() > 24) return false;
        BigDecimal normalized = value.stripTrailingZeros();
        return Math.max(normalized.precision(), normalized.scale()) <= 24;
    }

    @AssertTrue(message = "图表点日期须在 2000–2100 年，对照期间须包含该日期且跨度小于 366 天")
    public boolean isDateRangeValid() {
        if (date == null) return true;
        if (date.getYear() < 2000 || date.getYear() > 2100) return false;
        if (comparisonStart == null && comparisonEnd == null) return true;
        return comparisonStart != null && comparisonEnd != null
                && !date.isBefore(comparisonStart) && !date.isAfter(comparisonEnd)
                && ChronoUnit.DAYS.between(comparisonStart, comparisonEnd) < 366;
    }

    static final class PointDateDeserializer extends JsonDeserializer<LocalDate> {
        @Override
        public LocalDate deserialize(JsonParser parser, DeserializationContext context) throws IOException {
            if (!parser.hasToken(JsonToken.VALUE_STRING)) {
                return context.reportInputMismatch(LocalDate.class, "图表点日期须为 YYYY-MM-DD 字符串");
            }
            String value = parser.getText();
            try {
                return LocalDate.parse(value);
            } catch (DateTimeParseException invalidDate) {
                throw context.weirdStringException(value, LocalDate.class, "图表点日期须为有效的 YYYY-MM-DD");
            }
        }
    }
}
