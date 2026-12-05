package ae2.api.integrations.igtooltip.styles;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.text.DecimalFormat;
import java.text.DecimalFormatSymbols;
import java.util.Locale;

public enum NumberFormat {
    FULL,
    COMPACT,
    COMMAS,
    NONE;

    private static String compact(long value) {
        var amount = BigDecimal.valueOf(value);
        var divisor = BigDecimal.ONE;
        var suffixes = new String[]{"", "k", "M", "G", "T", "P", "E"};
        int unit = 0;
        while (unit < suffixes.length - 1 && amount.abs().compareTo(divisor.multiply(BigDecimal.valueOf(1000))) >= 0) {
            divisor = divisor.multiply(BigDecimal.valueOf(1000));
            unit++;
        }
        return amount.divide(divisor, 1, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString() + suffixes[unit];
    }

    public String format(long value) {
        return switch (this) {
            case FULL -> Long.toString(value);
            case NONE -> "";
            case COMMAS -> new DecimalFormat("#,##0", DecimalFormatSymbols.getInstance(Locale.ROOT)).format(value);
            case COMPACT -> compact(value);
        };
    }
}
