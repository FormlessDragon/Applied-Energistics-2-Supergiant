package ae2.client.gui.starmap;

/**
 * Optional overlay integration. Installed by the JEI plugin only after JEI has loaded.
 */
public interface StarmapJeiBridge {
    StarmapJeiBridge NONE = new StarmapJeiBridge() {
    };

    default void draw(GuiStarmap screen) {
    }

    default boolean over(GuiStarmap screen, int x, int y) {
        return false;
    }
}
