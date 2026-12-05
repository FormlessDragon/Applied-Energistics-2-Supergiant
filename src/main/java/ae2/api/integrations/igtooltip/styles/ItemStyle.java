package ae2.api.integrations.igtooltip.styles;

/**
 * Optional style overrides. Unset properties use the backend's defaults.
 * Styles are read when an element or layout is inserted; later changes do not alter existing elements.
 */
public final class ItemStyle {
    private Integer width;
    private Integer height;

    public Integer width() {
        return width;
    }

    public ItemStyle width(Integer value) {
        this.width = value;
        return this;
    }

    public Integer height() {
        return height;
    }

    public ItemStyle height(Integer value) {
        this.height = value;
        return this;
    }
}
