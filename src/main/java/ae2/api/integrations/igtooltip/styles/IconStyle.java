package ae2.api.integrations.igtooltip.styles;

/**
 * Optional style overrides. Unset properties use the backend's defaults.
 * Styles are read when an element or layout is inserted; later changes do not alter existing elements.
 */
public final class IconStyle {
    private Integer width;
    private Integer height;
    private Integer textureWidth;
    private Integer textureHeight;

    public Integer width() {
        return width;
    }

    public IconStyle width(Integer value) {
        this.width = value;
        return this;
    }

    public Integer height() {
        return height;
    }

    public IconStyle height(Integer value) {
        this.height = value;
        return this;
    }

    public Integer textureWidth() {
        return textureWidth;
    }

    public IconStyle textureWidth(Integer value) {
        this.textureWidth = value;
        return this;
    }

    public Integer textureHeight() {
        return textureHeight;
    }

    public IconStyle textureHeight(Integer value) {
        this.textureHeight = value;
        return this;
    }
}
