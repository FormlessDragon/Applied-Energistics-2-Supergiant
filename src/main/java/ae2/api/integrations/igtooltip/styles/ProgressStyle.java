package ae2.api.integrations.igtooltip.styles;

/**
 * Optional style overrides. Unset properties use the backend's defaults.
 * Styles are read when an element or layout is inserted; later changes do not alter existing elements.
 */
public final class ProgressStyle {
    private Integer width;
    private Integer height;
    private Integer borderColor;
    private Integer backgroundColor;
    private Integer filledColor;
    private Integer alternateFilledColor;
    private Boolean showText;
    private NumberFormat numberFormat;
    private String prefix;
    private String suffix;
    private Boolean lifeBar;
    private Boolean armorBar;

    public Integer width() {
        return width;
    }

    public ProgressStyle width(Integer value) {
        this.width = value;
        return this;
    }

    public Integer height() {
        return height;
    }

    public ProgressStyle height(Integer value) {
        this.height = value;
        return this;
    }

    public Integer borderColor() {
        return borderColor;
    }

    public ProgressStyle borderColor(Integer value) {
        this.borderColor = value;
        return this;
    }

    public Integer backgroundColor() {
        return backgroundColor;
    }

    public ProgressStyle backgroundColor(Integer value) {
        this.backgroundColor = value;
        return this;
    }

    public Integer filledColor() {
        return filledColor;
    }

    public ProgressStyle filledColor(Integer value) {
        this.filledColor = value;
        return this;
    }

    public Integer alternateFilledColor() {
        return alternateFilledColor;
    }

    public ProgressStyle alternateFilledColor(Integer value) {
        this.alternateFilledColor = value;
        return this;
    }

    public Boolean showText() {
        return showText;
    }

    public ProgressStyle showText(Boolean value) {
        this.showText = value;
        return this;
    }

    public NumberFormat numberFormat() {
        return numberFormat;
    }

    public ProgressStyle numberFormat(NumberFormat value) {
        this.numberFormat = value;
        return this;
    }

    public String prefix() {
        return prefix;
    }

    public ProgressStyle prefix(String value) {
        this.prefix = value;
        return this;
    }

    public String suffix() {
        return suffix;
    }

    public ProgressStyle suffix(String value) {
        this.suffix = value;
        return this;
    }

    public Boolean lifeBar() {
        return lifeBar;
    }

    public ProgressStyle lifeBar(Boolean value) {
        this.lifeBar = value;
        return this;
    }

    public Boolean armorBar() {
        return armorBar;
    }

    public ProgressStyle armorBar(Boolean value) {
        this.armorBar = value;
        return this;
    }

    /**
     * Text-only fallback, matching TOP's prefix + formatted current value + suffix contract.
     */
    public String formatText(long current) {
        var format = numberFormat == null ? NumberFormat.FULL : numberFormat;
        return (prefix == null ? "" : prefix) + format.format(current) + (suffix == null ? "" : suffix);
    }
}
