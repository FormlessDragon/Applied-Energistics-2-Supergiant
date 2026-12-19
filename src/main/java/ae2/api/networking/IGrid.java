/*
 * The MIT License (MIT)
 *
 * Copyright (c) 2013 AlgorithmX2
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy of
 * this software and associated documentation files (the "Software"), to deal in
 * the Software without restriction, including without limitation the rights to
 * use, copy, modify, merge, publish, distribute, sublicense, and/or sell copies of
 * the Software, and to permit persons to whom the Software is furnished to do so,
 * subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in all
 * copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY, FITNESS
 * FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE AUTHORS OR
 * COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER LIABILITY, WHETHER
 * IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM, OUT OF OR IN
 * CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE SOFTWARE.
 */

package ae2.api.networking;

import ae2.api.networking.crafting.ICraftingService;
import ae2.api.networking.energy.IEnergyService;
import ae2.api.networking.events.GridEvent;
import ae2.api.networking.pathing.IPathingService;
import ae2.api.networking.spatial.ISpatialService;
import ae2.api.networking.storage.IStorageService;
import ae2.api.networking.ticking.ITickManager;
import com.google.gson.stream.JsonWriter;
import it.unimi.dsi.fastutil.objects.ReferenceLinkedOpenHashSet;

import java.io.IOException;
import java.util.List;
import java.util.Set;

/**
 * Gives you access to Grid based information.
 * <p>
 * Don't Implement.
 */
public interface IGrid {

    /**
     * Get Access to various grid modules
     *
     * @param iface face
     * @return the IGridCache you requested.
     */

    <C extends IGridService> C getService(Class<C> iface);

    /**
     * Post an event into the network event bus.
     *
     * @param ev - event to post
     * @return returns ev back to original poster
     */

    <T extends GridEvent> T postEvent(T ev);

    /**
     * get a list of the diversity of classes, you can use this to better detect which machines you're interested in,
     * rather than iterating the entire grid to test them.
     *
     * @return IReadOnlyCollection of all available host types (Of Type IGridHost).
     */

    Iterable<Class<?>> getMachineClasses();

    /**
     * Get machine nodes on the network.
     *
     * @param machineClass class of the machine associated with a grid node
     * @return all nodes belonging to machines of specified class. keep in mind that machines can have multiple nodes.
     */

    Iterable<IGridNode> getMachineNodes(Class<?> machineClass);

    /**
     * Get machines connected to the network via grid nodes.
     *
     * @param machineClass class of the machine associated with a grid node
     * @return all unique machines of specified class. if a machine is connected to the grid with multiple nodes, this
     * will only return the machine once.
     */

    <T> Set<T> getMachines(Class<T> machineClass);

    /**
     * Returns an immutable snapshot of hosts implementing the given interface or extending the given class.
     * Each host occurs once even if it has several nodes. Power and channel state are not filtered.
     */
    default <T> List<T> getMachinesAssignableTo(Class<T> type) {
        var hosts = new ReferenceLinkedOpenHashSet<T>();
        for (var machineClass : getMachineClasses()) {
            if (type.isAssignableFrom(machineClass)) {
                for (var node : getMachineNodes(machineClass)) {
                    hosts.add(type.cast(node.getOwner()));
                }
            }
        }
        return List.copyOf(hosts);
    }

    /**
     * Get machines connected to the network via grid nodes that are powered and have their needed channels.
     *
     * @param machineClass class of the machine associated with a grid node
     * @return all unique machines of specified class. if a machine is connected to the grid with multiple nodes, this
     * will only return the machine once.
     */

    <T> Set<T> getActiveMachines(Class<T> machineClass);

    /**
     * @return IReadOnlyCollection for all nodes on the network, node visitors are preferred.
     */

    Iterable<IGridNode> getNodes();

    /**
     * @return true if the last node has been removed from the grid.
     */
    boolean isEmpty();

    /**
     * @return the node considered the pivot point of the grid.
     */

    IGridNode getPivot();

    /**
     * @return The number of nodes in this grid.
     */
    int size();

    /**
     * Monotonically increasing revision for changes that can affect active machine queries.
     */
    default long getActiveMachineSetRevision() {
        return -1;
    }

    /**
     * Get this grids {@link ITickManager}.
     *
     * @see #getService(Class)
     */

    default ITickManager getTickManager() {
        return getService(ITickManager.class);
    }

    /**
     * Get this grids {@link IStorageService}.
     *
     * @see #getService(Class)
     */

    default IStorageService getStorageService() {
        return getService(IStorageService.class);
    }

    /**
     * Get this grids {@link IEnergyService}.
     *
     * @see #getService(Class)
     */

    default IEnergyService getEnergyService() {
        return getService(IEnergyService.class);
    }

    /**
     * Get this grids {@link ICraftingService}.
     *
     * @see #getService(Class)
     */

    default ICraftingService getCraftingService() {
        return getService(ICraftingService.class);
    }

    /**
     * Get this grids {@link IPathingService}.
     *
     * @see #getService(Class)
     */

    default IPathingService getPathingService() {
        return getService(IPathingService.class);
    }

    /**
     * Get this grids {@link ISpatialService}.
     *
     * @see #getService(Class)
     */

    default ISpatialService getSpatialService() {
        return getService(ISpatialService.class);
    }

    /**
     * Dump debug information about this grid to the given JSON writer.
     */
    void export(JsonWriter jsonWriter) throws IOException;
}
