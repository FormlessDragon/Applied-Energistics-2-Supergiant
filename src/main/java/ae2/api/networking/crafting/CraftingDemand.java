package ae2.api.networking.crafting;

/** Resolve a root demand once against the network baseline. */
public record CraftingDemand(long quantity, boolean fillTo) {
    public CraftingDemand {
        if (quantity <= 0) throw new IllegalArgumentException("Non-positive crafting demand");
    }

    public long required(long available) {
        return fillTo ? Math.max(0, quantity - Math.max(0, available)) : quantity;
    }
}
