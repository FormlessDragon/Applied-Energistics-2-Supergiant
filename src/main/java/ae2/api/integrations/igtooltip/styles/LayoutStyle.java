package ae2.api.integrations.igtooltip.styles;

/**
 * Optional style overrides. Unset properties use the backend's defaults.
 * Styles are read when an element or layout is inserted; later changes do not alter existing elements.
 */
public final class LayoutStyle {
    private Integer borderColor;
    private Integer spacing;
    private Alignment alignment;
    private boolean hasBorderColor;

    public boolean hasBorderColor() {
        return hasBorderColor;
    }

    public Integer borderColor() {
        return borderColor;
    }

    public LayoutStyle borderColor(Integer value) {
        this.borderColor = value;
        this.hasBorderColor = true;
        return this;
    }

    public Integer spacing() {
        return spacing;
    }

    public LayoutStyle spacing(Integer value) {
        this.spacing = value;
        return this;
    }

    public Alignment alignment() {
        return alignment;
    }

    public LayoutStyle alignment(Alignment value) {
        this.alignment = value;
        return this;
    }
}
