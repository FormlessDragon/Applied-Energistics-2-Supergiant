/*
 * The MIT License (MIT)
 *
 * Copyright (c) 2021 TeamAppliedEnergistics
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

package ae2.api.ids;

import net.minecraft.block.Block;
import net.minecraft.util.ResourceLocation;

/**
 * Contains {@link Block} ids for various blocks defined by Ae2.
 */
@SuppressWarnings("unused")
public final class AEBlockIds {

    ///
    /// WORLDGEN/MISC
    ///
    // Budding certus quartz
    public static final ResourceLocation FLAWLESS_BUDDING_QUARTZ = id("flawless_budding_quartz");
    public static final ResourceLocation FLAWED_BUDDING_QUARTZ = id("flawed_budding_quartz");
    public static final ResourceLocation CHIPPED_BUDDING_QUARTZ = id("chipped_budding_quartz");
    public static final ResourceLocation DAMAGED_BUDDING_QUARTZ = id("damaged_budding_quartz");
    // Certus quartz clusters
    public static final ResourceLocation SMALL_QUARTZ_BUD = id("small_quartz_bud");
    public static final ResourceLocation MEDIUM_QUARTZ_BUD = id("medium_quartz_bud");
    public static final ResourceLocation LARGE_QUARTZ_BUD = id("large_quartz_bud");
    public static final ResourceLocation QUARTZ_CLUSTER = id("quartz_cluster");
    public static final ResourceLocation ENTRO_BUDDING_FULLY = id("entro_budding_fully");
    public static final ResourceLocation ENTRO_BUDDING_MOSTLY = id("entro_budding_mostly");
    public static final ResourceLocation ENTRO_BUDDING_HALF = id("entro_budding_half");
    public static final ResourceLocation ENTRO_BUDDING_HARDLY = id("entro_budding_hardly");
    public static final ResourceLocation ENTRO_CLUSTER_SMALL = id("entro_cluster_small");
    public static final ResourceLocation ENTRO_CLUSTER_MEDIUM = id("entro_cluster_medium");
    public static final ResourceLocation ENTRO_CLUSTER_LARGE = id("entro_cluster_large");
    public static final ResourceLocation ENTRO_CLUSTER = id("entro_cluster");

    public static final ResourceLocation MYSTERIOUS_CUBE = id("mysterious_cube");
    public static final ResourceLocation NOT_SO_MYSTERIOUS_CUBE = id("not_so_mysterious_cube");
    public static final ResourceLocation QUARTZ_FIXTURE = id("quartz_fixture");
    public static final ResourceLocation SKY_STONE_CHEST = id("sky_stone_chest");
    public static final ResourceLocation SMOOTH_SKY_STONE_CHEST = id("smooth_sky_stone_chest");
    public static final ResourceLocation SKY_STONE_TANK = id("sky_stone_tank");
    public static final ResourceLocation LIGHT_DETECTOR = id("light_detector");
    public static final ResourceLocation PAINT = id("paint");
    public static final ResourceLocation DEBUG_ITEM_GEN = id("debug_item_gen");
    public static final ResourceLocation DEBUG_CUBE_GEN = id("debug_cube_gen");
    public static final ResourceLocation DEBUG_PHANTOM_NODE = id("debug_phantom_node");
    public static final ResourceLocation DEBUG_ENERGY_GEN = id("debug_energy_gen");
    public static final ResourceLocation CRAFTING_TREE_TEST = id("crafting_tree_test");
    public static final ResourceLocation RECIPE_TEST = id("recipe_test");

    ///
    /// ME NETWORK
    ///
    public static final ResourceLocation INSCRIBER = id("inscriber");
    public static final ResourceLocation CRYSTAL_ASSEMBLER = id("crystal_assembler");
    public static final ResourceLocation CRYSTAL_FIXER = id("crystal_fixer");
    public static final ResourceLocation INGREDIENT_BUFFER = id("ingredient_buffer");
    public static final ResourceLocation CANER = id("caner");
    public static final ResourceLocation WIRELESS_ACCESS_POINT = id("wireless_access_point");
    public static final ResourceLocation DENSE_BEAM_FORMER = id("dense_beam_former");
    public static final ResourceLocation CHARGER = id("charger");
    public static final ResourceLocation QUANTUM_RING = id("quantum_ring");
    public static final ResourceLocation QUANTUM_LINK = id("quantum_link");
    public static final ResourceLocation CONTROLLER = id("controller");
    public static final ResourceLocation DRIVE = id("drive");
    public static final ResourceLocation ME_CHEST = id("chest");
    public static final ResourceLocation INTERFACE = id("interface");
    public static final ResourceLocation CELL_WORKBENCH = id("cell_workbench");
    public static final ResourceLocation IO_PORT = id("io_port");
    public static final ResourceLocation CONDENSER = id("condenser");
    public static final ResourceLocation ENERGY_ACCEPTOR = id("energy_acceptor");
    public static final ResourceLocation CRYSTAL_RESONANCE_GENERATOR = id("crystal_resonance_generator");

    public static final ResourceLocation VIBRATION_CHAMBER = id("vibration_chamber");
    public static final ResourceLocation GROWTH_ACCELERATOR = id("growth_accelerator");
    public static final ResourceLocation ENERGY_CELL = id("energy_cell");
    public static final ResourceLocation DENSE_ENERGY_CELL = id("dense_energy_cell");
    public static final ResourceLocation CABLE_BUS = id("cable_bus");

    ///
    /// SPATIAL
    ///
    public static final ResourceLocation MATRIX_FRAME = id("matrix_frame");
    public static final ResourceLocation TINY_TNT = id("tiny_tnt");
    public static final ResourceLocation SPATIAL_PYLON = id("spatial_pylon");
    public static final ResourceLocation SPATIAL_IO_PORT = id("spatial_io_port");
    public static final ResourceLocation SPATIAL_ANCHOR = id("spatial_anchor");

    ///
    /// AUTO CRAFTING
    ///
    public static final ResourceLocation CREATIVE_ENERGY_CELL = id("creative_energy_cell");
    public static final ResourceLocation CRAFTING_UNIT = id("crafting_unit");
    public static final ResourceLocation CRAFTING_ACCELERATOR = id("crafting_accelerator");
    public static final ResourceLocation CRAFTING_ACCELERATOR_4X = id("4x_crafting_accelerator");
    public static final ResourceLocation CRAFTING_STORAGE_1K = id("1k_crafting_storage");
    public static final ResourceLocation CRAFTING_STORAGE_4K = id("4k_crafting_storage");
    public static final ResourceLocation CRAFTING_STORAGE_16K = id("16k_crafting_storage");
    public static final ResourceLocation CRAFTING_STORAGE_64K = id("64k_crafting_storage");
    public static final ResourceLocation CRAFTING_STORAGE_256K = id("256k_crafting_storage");
    public static final ResourceLocation CRAFTING_MONITOR = id("crafting_monitor");
    public static final ResourceLocation PATTERN_PROVIDER = id("pattern_provider");
    public static final ResourceLocation REQUESTER = id("requester");
    public static final ResourceLocation PATTERN_STARMAP_DISPATCHER = id("pattern_starmap_dispatcher");
    public static final ResourceLocation MOLECULAR_ASSEMBLER = id("molecular_assembler");

    ///
    /// DECORATIVE BLOCKS
    ///
    public static final ResourceLocation QUARTZ_BLOCK = id("quartz_block");
    public static final ResourceLocation CUT_QUARTZ_BLOCK = id("cut_quartz_block");
    public static final ResourceLocation SMOOTH_QUARTZ_BLOCK = id("smooth_quartz_block");
    public static final ResourceLocation QUARTZ_BRICKS = id("quartz_bricks");
    public static final ResourceLocation QUARTZ_PILLAR = id("quartz_pillar");
    public static final ResourceLocation CHISELED_QUARTZ_BLOCK = id("chiseled_quartz_block");
    public static final ResourceLocation FLUIX_BLOCK = id("fluix_block");
    public static final ResourceLocation ENTRO_BLOCK = id("entro_block");
    public static final ResourceLocation MACHINE_FRAME = id("machine_frame");
    public static final ResourceLocation SKY_STONE_BLOCK = id("sky_stone_block");
    public static final ResourceLocation SMOOTH_SKY_STONE_BLOCK = id("smooth_sky_stone_block");
    public static final ResourceLocation SKY_STONE_BRICK = id("sky_stone_brick");
    public static final ResourceLocation SKY_STONE_SMALL_BRICK = id("sky_stone_small_brick");
    public static final ResourceLocation QUARTZ_GLASS = id("quartz_glass");
    public static final ResourceLocation QUARTZ_VIBRANT_GLASS = id("quartz_vibrant_glass");

    ///
    /// STAIRS
    ///
    public static final ResourceLocation SKY_STONE_STAIRS = id("sky_stone_stairs");
    public static final ResourceLocation SMOOTH_SKY_STONE_STAIRS = id("smooth_sky_stone_stairs");
    public static final ResourceLocation SKY_STONE_BRICK_STAIRS = id("sky_stone_brick_stairs");
    public static final ResourceLocation SKY_STONE_SMALL_BRICK_STAIRS = id("sky_stone_small_brick_stairs");
    public static final ResourceLocation FLUIX_STAIRS = id("fluix_stairs");
    public static final ResourceLocation QUARTZ_STAIRS = id("quartz_stairs");
    public static final ResourceLocation CUT_QUARTZ_STAIRS = id("cut_quartz_stairs");
    public static final ResourceLocation SMOOTH_QUARTZ_STAIRS = id("smooth_quartz_stairs");
    public static final ResourceLocation QUARTZ_BRICK_STAIRS = id("quartz_brick_stairs");
    public static final ResourceLocation CHISELED_QUARTZ_STAIRS = id("chiseled_quartz_stairs");
    public static final ResourceLocation QUARTZ_PILLAR_STAIRS = id("quartz_pillar_stairs");

    ///
    /// WALLS
    ///
    public static final ResourceLocation SKY_STONE_WALL = id("sky_stone_wall");
    public static final ResourceLocation SMOOTH_SKY_STONE_WALL = id("smooth_sky_stone_wall");
    public static final ResourceLocation SKY_STONE_BRICK_WALL = id("sky_stone_brick_wall");
    public static final ResourceLocation SKY_STONE_SMALL_BRICK_WALL = id("sky_stone_small_brick_wall");
    public static final ResourceLocation FLUIX_WALL = id("fluix_wall");
    public static final ResourceLocation QUARTZ_WALL = id("quartz_wall");
    public static final ResourceLocation CUT_QUARTZ_WALL = id("cut_quartz_wall");
    public static final ResourceLocation SMOOTH_QUARTZ_WALL = id("smooth_quartz_wall");
    public static final ResourceLocation QUARTZ_BRICK_WALL = id("quartz_brick_wall");
    public static final ResourceLocation CHISELED_QUARTZ_WALL = id("chiseled_quartz_wall");
    public static final ResourceLocation QUARTZ_PILLAR_WALL = id("quartz_pillar_wall");

    ///
    /// SLABS
    ///
    public static final ResourceLocation SKY_STONE_SLAB = id("sky_stone_slab");
    public static final ResourceLocation SMOOTH_SKY_STONE_SLAB = id("smooth_sky_stone_slab");
    public static final ResourceLocation SKY_STONE_BRICK_SLAB = id("sky_stone_brick_slab");
    public static final ResourceLocation SKY_STONE_SMALL_BRICK_SLAB = id("sky_stone_small_brick_slab");
    public static final ResourceLocation FLUIX_SLAB = id("fluix_slab");
    public static final ResourceLocation QUARTZ_SLAB = id("quartz_slab");
    public static final ResourceLocation CUT_QUARTZ_SLAB = id("cut_quartz_slab");
    public static final ResourceLocation SMOOTH_QUARTZ_SLAB = id("smooth_quartz_slab");
    public static final ResourceLocation QUARTZ_BRICK_SLAB = id("quartz_brick_slab");
    public static final ResourceLocation CHISELED_QUARTZ_SLAB = id("chiseled_quartz_slab");
    public static final ResourceLocation QUARTZ_PILLAR_SLAB = id("quartz_pillar_slab");

    public static final ResourceLocation CRANK = id("crank");

    private static ResourceLocation id(String id) {
        return new ResourceLocation(AEConstants.MOD_ID, id);
    }
}
