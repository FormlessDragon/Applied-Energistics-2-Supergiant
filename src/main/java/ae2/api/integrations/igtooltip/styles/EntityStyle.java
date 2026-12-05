package ae2.api.integrations.igtooltip.styles;

/**
 * Optional style overrides. Unset properties use the backend's defaults.
 * Styles are read when an element or layout is inserted; later changes do not alter existing elements.
 */
public final class EntityStyle {
    private Integer width;
    private Integer height;
    private Float scale;

    public Integer width() {
        return width;
    }

    public EntityStyle width(Integer value) {
        this.width = value;
        return this;
    }

    public Integer height() {
        return height;
    }

    public EntityStyle height(Integer value) {
        this.height = value;
        return this;
    }

    public Float scale() {
        return scale;
    }

    public EntityStyle scale(Float value) {
        this.scale = value;
        return this;
    }
}
