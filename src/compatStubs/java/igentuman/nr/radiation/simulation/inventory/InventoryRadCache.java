package igentuman.nr.radiation.simulation.inventory;

import net.minecraft.world.entity.LivingEntity;

public class InventoryRadCache {
    public static InventoryRadCache get(LivingEntity entity) {
        return new InventoryRadCache();
    }

    public void rescan(LivingEntity entity, long gameTime) {}
    public void markDirty() {}
    public double bqXRay() { return 0.0; }
    public double bqNeutron() { return 0.0; }
}
