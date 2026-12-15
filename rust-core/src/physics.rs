use rayon::prelude::*;

use crate::spatial_grid::SpatialGrid;

/// Entity can receive repulsion impulses (pushable, not a vehicle, not noPhysics).
pub const FLAG_PUSHABLE: u32 = 1 << 0;
/// Entity can exert repulsion impulses onto other entities.
pub const FLAG_CAN_PUSH: u32 = 1 << 1;
/// Entity's vanilla `LivingEntity#pushEntities` is bypassed during this tick.
/// When two `FLAG_BATCH_MANAGED` entities collide, each pair receives the symmetric
/// double-pass push strength matching vanilla's two-sided tick execution.
pub const FLAG_BATCH_MANAGED: u32 = 1 << 2;
/// Entity receives optional SIMD velocity damping.
pub const FLAG_APPLY_DAMPING: u32 = 1 << 3;

/// Read-only Structure of Arrays view over Java off-heap DirectByteBuffers.
pub struct EntitySoA<'a> {
    pub pos_x: &'a [f64],
    pub pos_y: &'a [f64],
    pub pos_z: &'a [f64],
    pub vel_x: &'a [f32],
    pub vel_y: &'a [f32],
    pub vel_z: &'a [f32],
    pub radius: &'a [f32],
    pub height: &'a [f32],
    pub flags: &'a [u32],
}

/// Writable Structure of Arrays view for computed per-entity deltas.
pub struct OutputSoA<'a> {
    pub out_dx: &'a mut [f32],
    pub out_dy: &'a mut [f32],
    pub out_dz: &'a mut [f32],
    pub out_neighbors: &'a mut [u32],
}

#[derive(Clone, Copy, Debug)]
pub struct PhysicsParams {
    /// Minimum cell width in blocks; automatically expanded if entities have larger radii.
    pub cell_size: f32,
    /// Vanilla single-direction repulsion factor (Minecraft default: 0.05).
    pub push_strength: f32,
    /// Optional velocity damping coefficient [0.0, 0.5] applied to FLAG_APPLY_DAMPING entities.
    pub damping: f32,
    /// Maximum impulse magnitude per tick to keep dense entity pits stable.
    pub max_impulse: f32,
}

impl Default for PhysicsParams {
    fn default() -> Self {
        Self {
            cell_size: 2.0,
            push_strength: 0.05,
            damping: 0.0,
            max_impulse: 1.5,
        }
    }
}

/// Chunk size tuned for L1 cache locality and Rayon work-stealing balance.
const PARALLEL_CHUNK_SIZE: usize = 64;

/// Runs the full Rust compute step:
/// 1. Adapts cell size to cover entity bounding radii within a 3x3x3 neighborhood.
/// 2. Rebuilds the flat 3D Spatial Hash Grid in-place (zero allocations after warmup).
/// 3. Computes entity-entity 3D AABB overlap + Minecraft repulsion impulses in parallel.
/// 4. Applies optional SIMD-vectorized velocity damping across 8-lane contiguous chunks.
pub fn compute_entity_physics(
    grid: &mut SpatialGrid,
    input: &EntitySoA<'_>,
    output: &mut OutputSoA<'_>,
    params: PhysicsParams,
    pool: &rayon::ThreadPool,
) {
    let count = input.pos_x.len();
    if count == 0 {
        return;
    }

    // Determine effective cell size so that 3x3x3 cell neighborhood covers all standard
    // and medium-large mobs (up to radius 3.0 -> cell_size 6.0).
    let max_extent = find_max_extent_simd(input.radius, input.height);
    let effective_cell_size = params
        .cell_size
        .max(max_extent.min(6.0))
        .clamp(1.0, 8.0);

    grid.build(
        input.pos_x,
        input.pos_y,
        input.pos_z,
        effective_cell_size,
        pool,
    );

    let base_push = (params.push_strength as f64).clamp(0.0, 1.0);
    let max_imp_sq = params.max_impulse * params.max_impulse;
    let max_imp = params.max_impulse;

    // Parallel broadphase + narrowphase repulsion pass.
    // Every output slice is partitioned into disjoint 64-entity chunks so Rayon workers
    // write exclusively to their own cache-line-aligned slices with zero lock contention.
    pool.install(|| {
        output
            .out_dx
            .par_chunks_mut(PARALLEL_CHUNK_SIZE)
            .zip(output.out_dy.par_chunks_mut(PARALLEL_CHUNK_SIZE))
            .zip(output.out_dz.par_chunks_mut(PARALLEL_CHUNK_SIZE))
            .zip(output.out_neighbors.par_chunks_mut(PARALLEL_CHUNK_SIZE))
            .enumerate()
            .for_each(|(chunk_idx, (((dx_chunk, dy_chunk), dz_chunk), n_chunk))| {
                let base_i = chunk_idx * PARALLEL_CHUNK_SIZE;
                let chunk_len = dx_chunk.len();

                for local_i in 0..chunk_len {
                    let i = base_i + local_i;
                    let flags_i = input.flags[i];

                    if (flags_i & FLAG_PUSHABLE) == 0 {
                        dx_chunk[local_i] = 0.0;
                        dy_chunk[local_i] = 0.0;
                        dz_chunk[local_i] = 0.0;
                        n_chunk[local_i] = 0;
                        continue;
                    }

                    let px = input.pos_x[i];
                    let py = input.pos_y[i];
                    let pz = input.pos_z[i];
                    let ri = input.radius[i] as f64;
                    let hi = input.height[i] as f64;
                    let py_top = py + hi;
                    let i_managed = (flags_i & FLAG_BATCH_MANAGED) != 0;

                    let (cx, cy, cz) = grid.entity_cell(i);

                    let mut acc_dx: f64 = 0.0;
                    let mut acc_dz: f64 = 0.0;
                    let mut neighbors: u32 = 0;

                    // Visit the 27-cell Moore neighborhood (3x3x3).
                    for oy in -1..=1 {
                        let ncy = cy.wrapping_add(oy);
                        for oz in -1..=1 {
                            let ncz = cz.wrapping_add(oz);
                            for ox in -1..=1 {
                                let ncx = cx.wrapping_add(ox);
                                let bucket = grid.bucket_slice(ncx, ncy, ncz);

                                for &j_u32 in bucket {
                                    let j = j_u32 as usize;
                                    if j == i {
                                        continue;
                                    }
                                    let flags_j = input.flags[j];
                                    if (flags_j & FLAG_CAN_PUSH) == 0 {
                                        continue;
                                    }
                                    // Reject distant cells that collided into the same hash bucket.
                                    if grid.entity_cell(j) != (ncx, ncy, ncz) {
                                        continue;
                                    }

                                    // Exact 3D AABB intersection (matches Minecraft Entity#getBoundingBox).
                                    let dx = input.pos_x[j] - px;
                                    let sum_r = ri + (input.radius[j] as f64);
                                    if dx.abs() >= sum_r {
                                        continue;
                                    }
                                    let dz = input.pos_z[j] - pz;
                                    if dz.abs() >= sum_r {
                                        continue;
                                    }
                                    let py_j = input.pos_y[j];
                                    let hj = input.height[j] as f64;
                                    if py >= py_j + hj || py_j >= py_top {
                                        continue;
                                    }

                                    neighbors = neighbors.saturating_add(1);

                                    // Exact Minecraft Entity#push(Entity) repulsion law.
                                    let max_abs = dx.abs().max(dz.abs());
                                    if max_abs >= 0.01 {
                                        let sqrt_max = max_abs.sqrt();
                                        let inv = (1.0 / sqrt_max).min(1.0);
                                        // If both entities bypass vanilla pushEntities, apply the
                                        // symmetric 2x pass (once for A->B, once for B->A).
                                        let pair_mult =
                                            if i_managed && (flags_j & FLAG_BATCH_MANAGED) != 0 {
                                                2.0
                                            } else {
                                                1.0
                                            };
                                        let factor = (inv / sqrt_max) * base_push * pair_mult;
                                        acc_dx -= dx * factor;
                                        acc_dz -= dz * factor;
                                    }
                                }
                            }
                        }
                    }

                    let mut out_x = acc_dx as f32;
                    let mut out_z = acc_dz as f32;

                    // Clamp extreme impulses to prevent tunneling in huge cramming pits.
                    let mag_sq = out_x * out_x + out_z * out_z;
                    if mag_sq > max_imp_sq && mag_sq.is_finite() {
                        let scale = max_imp / mag_sq.sqrt();
                        out_x *= scale;
                        out_z *= scale;
                    } else if !mag_sq.is_finite() {
                        out_x = 0.0;
                        out_z = 0.0;
                    }

                    dx_chunk[local_i] = out_x;
                    dy_chunk[local_i] = 0.0;
                    dz_chunk[local_i] = out_z;
                    n_chunk[local_i] = neighbors;
                }
            });
    });

    // Optional SIMD-vectorized damping pass across contiguous 8-wide lanes.
    let damping = params.damping.clamp(0.0, 0.5);
    if damping > 0.0 {
        apply_velocity_damping_simd(
            input.vel_x,
            input.vel_y,
            input.vel_z,
            input.flags,
            output.out_dx,
            output.out_dy,
            output.out_dz,
            damping,
            pool,
        );
    }
}

/// Scans `radius` and `height` in contiguous 8-element SIMD-friendly lanes to find the
/// maximum entity diameter/height extent needed for the 3x3x3 cell neighborhood.
#[inline]
fn find_max_extent_simd(radius: &[f32], height: &[f32]) -> f32 {
    let mut lane_max = [0.0f32; 8];
    let r_chunks = radius.chunks_exact(8);
    let h_chunks = height.chunks_exact(8);
    let r_rem = r_chunks.remainder();
    let h_rem = h_chunks.remainder();

    for (rc, hc) in r_chunks.zip(h_chunks) {
        for k in 0..8 {
            let extent = (rc[k] * 2.0).max(hc[k]);
            if extent > lane_max[k] {
                lane_max[k] = extent;
            }
        }
    }

    let mut max_val = 0.0f32;
    for &v in &lane_max {
        if v > max_val {
            max_val = v;
        }
    }
    for (&r, &h) in r_rem.iter().zip(h_rem.iter()) {
        let extent = (r * 2.0).max(h);
        if extent > max_val {
            max_val = extent;
        }
    }
    max_val
}

/// Vectorized branchless velocity damping pass.
/// Processes 8 entities per inner loop iteration so LLVM emits AVX2/NEON vector
/// FMA instructions directly over the 64-byte aligned SoA DirectByteBuffers.
#[allow(clippy::too_many_arguments)]
fn apply_velocity_damping_simd(
    vel_x: &[f32],
    vel_y: &[f32],
    vel_z: &[f32],
    flags: &[u32],
    out_dx: &mut [f32],
    out_dy: &mut [f32],
    out_dz: &mut [f32],
    damping: f32,
    pool: &rayon::ThreadPool,
) {
    const SIMD_CHUNK: usize = 256;

    pool.install(|| {
        out_dx
            .par_chunks_mut(SIMD_CHUNK)
            .zip(out_dy.par_chunks_mut(SIMD_CHUNK))
            .zip(out_dz.par_chunks_mut(SIMD_CHUNK))
            .enumerate()
            .for_each(|(chunk_idx, ((dx_c, dy_c), dz_c))| {
                let start = chunk_idx * SIMD_CHUNK;
                let end = start + dx_c.len();
                let vx_c = &vel_x[start..end];
                let vy_c = &vel_y[start..end];
                let vz_c = &vel_z[start..end];
                let fl_c = &flags[start..end];

                let full_lanes = dx_c.len() & !7;
                let mut i = 0;
                while i < full_lanes {
                    for k in 0..8 {
                        let idx = i + k;
                        let mask = (((fl_c[idx] & FLAG_APPLY_DAMPING) != 0) as u32) as f32;
                        let scale = -damping * mask;
                        dx_c[idx] += vx_c[idx] * scale;
                        dy_c[idx] += vy_c[idx] * scale;
                        dz_c[idx] += vz_c[idx] * scale;
                    }
                    i += 8;
                }
                while i < dx_c.len() {
                    let mask = (((fl_c[i] & FLAG_APPLY_DAMPING) != 0) as u32) as f32;
                    let scale = -damping * mask;
                    dx_c[i] += vx_c[i] * scale;
                    dy_c[i] += vy_c[i] * scale;
                    dz_c[i] += vz_c[i] * scale;
                    i += 1;
                }
            });
    });
}

#[cfg(test)]
mod tests {
    use super::*;

    fn test_pool() -> rayon::ThreadPool {
        rayon::ThreadPoolBuilder::new()
            .num_threads(4)
            .build()
            .unwrap()
    }

    /// Simple deterministic LCG for reproducible physics tests without extra crates.
    struct Rng(u64);
    impl Rng {
        fn next_f64(&mut self) -> f64 {
            self.0 = self.0.wrapping_mul(6364136223846793005).wrapping_add(1442695040888963407);
            ((self.0 >> 11) as f64) / ((1u64 << 53) as f64)
        }
    }

    #[test]
    fn spatial_grid_matches_bruteforce_exactly() {
        let pool = test_pool();
        let mut grid = SpatialGrid::new();
        let mut rng = Rng(0xDEAD_BEEF_CAFE_BABE);

        let n = 600;
        let mut pos_x = Vec::with_capacity(n);
        let mut pos_y = Vec::with_capacity(n);
        let mut pos_z = Vec::with_capacity(n);
        let mut radius = Vec::with_capacity(n);
        let mut height = Vec::with_capacity(n);
        let mut flags = Vec::with_capacity(n);

        for i in 0..n {
            pos_x.push(rng.next_f64() * 12.0 - 6.0);
            pos_y.push(64.0 + rng.next_f64() * 4.0);
            pos_z.push(rng.next_f64() * 12.0 - 6.0);
            radius.push(0.3 + (rng.next_f64() as f32) * 0.45);
            height.push(0.8 + (rng.next_f64() as f32) * 1.2);
            let f = if i % 10 == 0 {
                FLAG_CAN_PUSH
            } else {
                FLAG_PUSHABLE | FLAG_CAN_PUSH | FLAG_BATCH_MANAGED
            };
            flags.push(f);
        }

        let vel_x = vec![0.0f32; n];
        let vel_y = vec![0.0f32; n];
        let vel_z = vec![0.0f32; n];

        let mut out_dx = vec![0.0f32; n];
        let mut out_dy = vec![0.0f32; n];
        let mut out_dz = vec![0.0f32; n];
        let mut out_neighbors = vec![0u32; n];

        let params = PhysicsParams::default();
        let input = EntitySoA {
            pos_x: &pos_x,
            pos_y: &pos_y,
            pos_z: &pos_z,
            vel_x: &vel_x,
            vel_y: &vel_y,
            vel_z: &vel_z,
            radius: &radius,
            height: &height,
            flags: &flags,
        };
        let mut output = OutputSoA {
            out_dx: &mut out_dx,
            out_dy: &mut out_dy,
            out_dz: &mut out_dz,
            out_neighbors: &mut out_neighbors,
        };

        compute_entity_physics(&mut grid, &input, &mut output, params, &pool);

        // Compare every entity against O(N^2) reference calculation.
        for i in 0..n {
            let mut ref_dx = 0.0f64;
            let mut ref_dz = 0.0f64;
            let mut ref_neighbors = 0u32;

            if (flags[i] & FLAG_PUSHABLE) != 0 {
                let i_managed = (flags[i] & FLAG_BATCH_MANAGED) != 0;
                for j in 0..n {
                    if i == j || (flags[j] & FLAG_CAN_PUSH) == 0 {
                        continue;
                    }
                    let dx = pos_x[j] - pos_x[i];
                    let dz = pos_z[j] - pos_z[i];
                    let sum_r = (radius[i] + radius[j]) as f64;
                    if dx.abs() >= sum_r || dz.abs() >= sum_r {
                        continue;
                    }
                    if pos_y[i] >= pos_y[j] + (height[j] as f64)
                        || pos_y[j] >= pos_y[i] + (height[i] as f64)
                    {
                        continue;
                    }
                    ref_neighbors += 1;
                    let max_abs = dx.abs().max(dz.abs());
                    if max_abs >= 0.01 {
                        let s = max_abs.sqrt();
                        let inv = (1.0 / s).min(1.0);
                        let mult = if i_managed && (flags[j] & FLAG_BATCH_MANAGED) != 0 {
                            2.0
                        } else {
                            1.0
                        };
                        let factor = (inv / s) * (params.push_strength as f64) * mult;
                        ref_dx -= dx * factor;
                        ref_dz -= dz * factor;
                    }
                }
            }

            let mut rx = ref_dx as f32;
            let mut rz = ref_dz as f32;
            let mag_sq = rx * rx + rz * rz;
            if mag_sq > params.max_impulse * params.max_impulse {
                let s = params.max_impulse / mag_sq.sqrt();
                rx *= s;
                rz *= s;
            }

            assert_eq!(
                out_neighbors[i], ref_neighbors,
                "neighbor count mismatch at entity {i}"
            );
            assert!(
                (out_dx[i] - rx).abs() < 1e-4,
                "dx mismatch at entity {i}: got {}, expected {}",
                out_dx[i],
                rx
            );
            assert!(
                (out_dz[i] - rz).abs() < 1e-4,
                "dz mismatch at entity {i}: got {}, expected {}",
                out_dz[i],
                rz
            );
        }
    }

    #[test]
    fn vertical_separation_prevents_repulsion() {
        let pool = test_pool();
        let mut grid = SpatialGrid::new();

        let pos_x = [0.0, 0.1];
        let pos_y = [64.0, 66.5]; // Entity 0 is [64.0, 65.8], Entity 1 is [66.5, 68.3]
        let pos_z = [0.0, 0.0];
        let vel = [0.0f32; 2];
        let radius = [0.3f32; 2];
        let height = [1.8f32; 2];
        let flags = [FLAG_PUSHABLE | FLAG_CAN_PUSH | FLAG_BATCH_MANAGED; 2];

        let mut out_dx = [0.0f32; 2];
        let mut out_dy = [0.0f32; 2];
        let mut out_dz = [0.0f32; 2];
        let mut out_neighbors = [0u32; 2];

        let input = EntitySoA {
            pos_x: &pos_x,
            pos_y: &pos_y,
            pos_z: &pos_z,
            vel_x: &vel,
            vel_y: &vel,
            vel_z: &vel,
            radius: &radius,
            height: &height,
            flags: &flags,
        };
        let mut output = OutputSoA {
            out_dx: &mut out_dx,
            out_dy: &mut out_dy,
            out_dz: &mut out_dz,
            out_neighbors: &mut out_neighbors,
        };

        compute_entity_physics(&mut grid, &input, &mut output, PhysicsParams::default(), &pool);
        assert_eq!(out_neighbors, [0, 0]);
        assert_eq!(out_dx, [0.0, 0.0]);
        assert_eq!(out_dz, [0.0, 0.0]);
    }

    #[test]
    fn simd_damping_respects_flag_mask() {
        let pool = test_pool();
        let mut grid = SpatialGrid::new();

        let n = 19; // Non-multiple of 8 to exercise both SIMD and scalar tail.
        let pos_x: Vec<f64> = (0..n).map(|i| (i as f64) * 10.0).collect();
        let pos_y = vec![64.0; n];
        let pos_z = vec![0.0; n];
        let vel_x = vec![1.0f32; n];
        let vel_y = vec![0.5f32; n];
        let vel_z = vec![-2.0f32; n];
        let radius = vec![0.3f32; n];
        let height = vec![1.8f32; n];
        let flags: Vec<u32> = (0..n)
            .map(|i| {
                if i % 2 == 0 {
                    FLAG_PUSHABLE | FLAG_APPLY_DAMPING
                } else {
                    FLAG_PUSHABLE
                }
            })
            .collect();

        let mut out_dx = vec![0.0f32; n];
        let mut out_dy = vec![0.0f32; n];
        let mut out_dz = vec![0.0f32; n];
        let mut out_neighbors = vec![0u32; n];

        let params = PhysicsParams {
            damping: 0.1,
            ..Default::default()
        };

        compute_entity_physics(
            &mut grid,
            &EntitySoA {
                pos_x: &pos_x,
                pos_y: &pos_y,
                pos_z: &pos_z,
                vel_x: &vel_x,
                vel_y: &vel_y,
                vel_z: &vel_z,
                radius: &radius,
                height: &height,
                flags: &flags,
            },
            &mut OutputSoA {
                out_dx: &mut out_dx,
                out_dy: &mut out_dy,
                out_dz: &mut out_dz,
                out_neighbors: &mut out_neighbors,
            },
            params,
            &pool,
        );

        for i in 0..n {
            if i % 2 == 0 {
                assert!((out_dx[i] + 0.1).abs() < 1e-6);
                assert!((out_dy[i] + 0.05).abs() < 1e-6);
                assert!((out_dz[i] - 0.2).abs() < 1e-6);
            } else {
                assert_eq!(out_dx[i], 0.0);
                assert_eq!(out_dy[i], 0.0);
                assert_eq!(out_dz[i], 0.0);
            }
        }
    }
}
