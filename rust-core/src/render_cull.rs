use rayon::prelude::*;

use crate::spatial_grid::SpatialGrid;

/// Input flag: object must never be culled by angular-size or crowd-density rules
/// (e.g. players, bosses, named mobs, offscreen BlockEntities like beacons).
pub const RENDER_FLAG_ALWAYS_VISIBLE: u32 = 1 << 0;
/// Input flag: object casts a ground shadow eligible for shadow-distance culling.
pub const RENDER_FLAG_HAS_SHADOW: u32 = 1 << 1;

/// Output mask bit 0: object passed frustum, distance, angular-size, and density culling.
pub const OUT_VISIBLE: u32 = 1 << 0;
/// Output mask bit 1: object's ground shadow should be rendered.
pub const OUT_SHADOW_VISIBLE: u32 = 1 << 1;

/// Read-only Structure of Arrays view for client render culling (entities or BlockEntities).
pub struct RenderCullSoA<'a> {
    pub pos_x: &'a [f64],
    pub pos_y: &'a [f64],
    pub pos_z: &'a [f64],
    pub radius: &'a [f32],
    pub flags: &'a [u32],
}

#[derive(Clone, Copy, Debug)]
pub struct RenderCullParams {
    pub cam_x: f64,
    pub cam_y: f64,
    pub cam_z: f64,
    /// 6 normalized frustum planes in camera-relative coordinates:
    /// `[nx0, ny0, nz0, d0, ..., nx5, ny5, nz5, d5]`.
    pub planes: [f32; 24],
    pub max_dist: f32,
    pub shadow_max_dist: f32,
    pub min_angular_size: f32,
    pub close_protect_dist: f32,
    /// Cell width in blocks for crowd-density budgeting (`<= 0.0` disables density culling).
    pub density_cell_size: f32,
    /// Maximum visible non-protected entities per 3D cell (`0` disables density culling).
    pub max_per_cell: u32,
}

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct RenderCullStats {
    pub culled_objects: u32,
    pub culled_shadows: u32,
}

/// Persistent reusable scratch buffers for zero-allocation per-frame render culling.
#[derive(Default)]
pub struct RenderCullScratch {
    dist_sq: Vec<f32>,
    cell_coords: Vec<(i32, i32, i32)>,
    cell_hashes: Vec<u32>,
    bucket_counts: Vec<u32>,
    bucket_offsets: Vec<u32>,
    bucket_cursor: Vec<u32>,
    sorted_indices: Vec<u32>,
    cell_scratch: Vec<u32>,
}

impl RenderCullScratch {
    pub fn new() -> Self {
        Self::default()
    }
}

/// Runs parallel SIMD-friendly 6-plane frustum, distance, projected screen-size,
/// ground-shadow distance, and optional 3D crowd-density culling over off-heap SoA buffers.
pub fn cull_render_batch(
    scratch: &mut RenderCullScratch,
    input: &RenderCullSoA<'_>,
    out_mask: &mut [u32],
    params: &RenderCullParams,
    pool: &rayon::ThreadPool,
) -> RenderCullStats {
    let count = input.pos_x.len();
    if count == 0 {
        return RenderCullStats::default();
    }

    if scratch.dist_sq.len() < count {
        scratch.dist_sq.resize(count, 0.0);
    }

    let max_dist_sq = params.max_dist * params.max_dist;
    let shadow_max_sq = params.shadow_max_dist * params.shadow_max_dist;
    let close_sq = params.close_protect_dist * params.close_protect_dist;
    let min_ang_sq = params.min_angular_size * params.min_angular_size;
    let planes = params.planes;
    let cam_x = params.cam_x;
    let cam_y = params.cam_y;
    let cam_z = params.cam_z;

    let dist_sq_slice = &mut scratch.dist_sq[..count];

    // Phase 1: Parallel SIMD-friendly frustum + distance + angular-size + shadow test.
    let eval_item = |i: usize| -> (u32, f32) {
        let rx = (input.pos_x[i] - cam_x) as f32;
        let ry = (input.pos_y[i] - cam_y) as f32;
        let rz = (input.pos_z[i] - cam_z) as f32;
        let d_sq = rx * rx + ry * ry + rz * rz;
        let flags = input.flags[i];
        let always_vis = (flags & RENDER_FLAG_ALWAYS_VISIBLE) != 0;
        let has_shadow = (flags & RENDER_FLAG_HAS_SHADOW) != 0;

        if always_vis {
            let shadow_bit = if has_shadow && d_sq <= shadow_max_sq {
                OUT_SHADOW_VISIBLE
            } else {
                0
            };
            return (OUT_VISIBLE | shadow_bit, d_sq);
        }

        // Hard distance cutoff.
        if d_sq > max_dist_sq {
            return (0, d_sq);
        }

        // Safety margin (+0.5 blocks) prevents pop-in for animated limbs/modded bounding boxes.
        let r = input.radius[i].max(0.25) + 0.5;

        // 6-plane frustum sphere test (camera-relative coordinates).
        if !sphere_in_frustum(rx, ry, rz, r, &planes) {
            return (0, d_sq);
        }

        // Projected angular size culling beyond close_protect_dist:
        // (radius / dist) < min_angular_size  <=>  radius^2 < min_angular_size^2 * dist^2
        if d_sq > close_sq && min_ang_sq > 0.0 {
            let raw_r = input.radius[i].max(0.15);
            if raw_r * raw_r < min_ang_sq * d_sq {
                return (0, d_sq);
            }
        }

        let shadow_bit = if has_shadow && d_sq <= shadow_max_sq {
            OUT_SHADOW_VISIBLE
        } else {
            0
        };
        (OUT_VISIBLE | shadow_bit, d_sq)
    };

    if count >= 256 {
        pool.install(|| {
            out_mask
                .par_chunks_mut(64)
                .zip(dist_sq_slice.par_chunks_mut(64))
                .enumerate()
                .for_each(|(chunk_idx, (mask_c, dist_c))| {
                    let base = chunk_idx * 64;
                    for k in 0..mask_c.len() {
                        let (m, d) = eval_item(base + k);
                        mask_c[k] = m;
                        dist_c[k] = d;
                    }
                });
        });
    } else {
        for i in 0..count {
            let (m, d) = eval_item(i);
            out_mask[i] = m;
            dist_sq_slice[i] = d;
        }
    }

    // Phase 2: Optional 3D Crowd-Density Budget (keeps the K closest visible entities per cell).
    if params.density_cell_size > 0.0 && params.max_per_cell > 0 && count > params.max_per_cell as usize {
        apply_crowd_density_budget(
            scratch,
            input,
            out_mask,
            params.density_cell_size,
            params.max_per_cell as usize,
            close_sq,
        );
    }

    // Phase 3: Tally culled object and shadow counts for client FPS telemetry.
    let mut culled_objects: u32 = 0;
    let mut culled_shadows: u32 = 0;
    for i in 0..count {
        let m = out_mask[i];
        if (m & OUT_VISIBLE) == 0 {
            culled_objects += 1;
        } else if (input.flags[i] & RENDER_FLAG_HAS_SHADOW) != 0 && (m & OUT_SHADOW_VISIBLE) == 0 {
            culled_shadows += 1;
        }
    }

    RenderCullStats {
        culled_objects,
        culled_shadows,
    }
}

#[inline(always)]
fn sphere_in_frustum(rx: f32, ry: f32, rz: f32, radius: f32, planes: &[f32; 24]) -> bool {
    let neg_r = -radius;
    let p0 = planes[0] * rx + planes[1] * ry + planes[2] * rz + planes[3];
    let p1 = planes[4] * rx + planes[5] * ry + planes[6] * rz + planes[7];
    let p2 = planes[8] * rx + planes[9] * ry + planes[10] * rz + planes[11];
    let p3 = planes[12] * rx + planes[13] * ry + planes[14] * rz + planes[15];
    let p4 = planes[16] * rx + planes[17] * ry + planes[18] * rz + planes[19];
    let p5 = planes[20] * rx + planes[21] * ry + planes[22] * rz + planes[23];
    (p0 >= neg_r) & (p1 >= neg_r) & (p2 >= neg_r) & (p3 >= neg_r) & (p4 >= neg_r) & (p5 >= neg_r)
}

/// Groups visible non-protected entities into flat 3D spatial cells and culls excess entities
/// beyond `max_per_cell` (keeping the closest to the camera via O(C) `select_nth_unstable_by`).
fn apply_crowd_density_budget(
    scratch: &mut RenderCullScratch,
    input: &RenderCullSoA<'_>,
    out_mask: &mut [u32],
    cell_size: f32,
    max_per_cell: usize,
    close_sq: f32,
) {
    let count = input.pos_x.len();
    let inv_cell = 1.0 / (cell_size as f64).clamp(1.0, 16.0);

    let required_table = count.saturating_mul(2).next_power_of_two().max(512);
    if scratch.bucket_counts.len() < required_table {
        scratch.bucket_counts.resize(required_table, 0);
        scratch.bucket_offsets.resize(required_table + 1, 0);
        scratch.bucket_cursor.resize(required_table, 0);
    }
    let table_size = scratch.bucket_counts.len();
    let mask = table_size - 1;

    if scratch.cell_coords.len() < count {
        scratch.cell_coords.resize(count, (0, 0, 0));
        scratch.cell_hashes.resize(count, 0);
        scratch.sorted_indices.resize(count, 0);
    }

    scratch.bucket_counts.fill(0);

    let mut eligible = 0usize;
    for i in 0..count {
        // Only budget currently visible, non-protected entities outside close_protect_dist.
        if (out_mask[i] & OUT_VISIBLE) == 0
            || (input.flags[i] & RENDER_FLAG_ALWAYS_VISIBLE) != 0
            || scratch.dist_sq[i] <= close_sq
        {
            scratch.cell_hashes[i] = u32::MAX;
            continue;
        }
        let cx = (input.pos_x[i] * inv_cell).floor() as i32;
        let cy = (input.pos_y[i] * inv_cell).floor() as i32;
        let cz = (input.pos_z[i] * inv_cell).floor() as i32;
        let b = (SpatialGrid::hash_cell(cx, cy, cz) as usize) & mask;
        scratch.cell_coords[i] = (cx, cy, cz);
        scratch.cell_hashes[i] = b as u32;
        scratch.bucket_counts[b] += 1;
        eligible += 1;
    }

    if eligible <= max_per_cell {
        return;
    }

    // Exclusive prefix sum over buckets.
    let mut running: u32 = 0;
    for b in 0..table_size {
        scratch.bucket_offsets[b] = running;
        scratch.bucket_cursor[b] = running;
        running += scratch.bucket_counts[b];
    }
    scratch.bucket_offsets[table_size] = running;

    // Scatter eligible entity indices into bucket slices.
    for i in 0..count {
        let h = scratch.cell_hashes[i];
        if h == u32::MAX {
            continue;
        }
        let b = h as usize;
        let dst = scratch.bucket_cursor[b] as usize;
        scratch.sorted_indices[dst] = i as u32;
        scratch.bucket_cursor[b] = (dst + 1) as u32;
    }

    // Only touch buckets that exceed `max_per_cell` (almost all buckets are skipped in O(1)!).
    for b in 0..table_size {
        let b_count = scratch.bucket_counts[b] as usize;
        if b_count <= max_per_cell {
            continue;
        }
        let start = scratch.bucket_offsets[b] as usize;
        let end = start + b_count;

        // Group exact cell coordinates inside this hash bucket to guard against hash collisions.
        scratch.cell_scratch.clear();
        scratch.cell_scratch.extend_from_slice(&scratch.sorted_indices[start..end]);

        // Sort by exact cell coord first (rarely > 1 distinct cell per bucket), then partition.
        let coords = &scratch.cell_coords;
        let dists = &scratch.dist_sq;
        scratch.cell_scratch.sort_unstable_by(|&a, &b_idx| {
            coords[a as usize].cmp(&coords[b_idx as usize])
        });

        let mut seg_start = 0usize;
        let len = scratch.cell_scratch.len();
        while seg_start < len {
            let target_coord = coords[scratch.cell_scratch[seg_start] as usize];
            let mut seg_end = seg_start + 1;
            while seg_end < len && coords[scratch.cell_scratch[seg_end] as usize] == target_coord {
                seg_end += 1;
            }
            let seg_len = seg_end - seg_start;
            if seg_len > max_per_cell {
                let seg = &mut scratch.cell_scratch[seg_start..seg_end];
                seg.select_nth_unstable_by(max_per_cell, |&a, &b_idx| {
                    dists[a as usize]
                        .partial_cmp(&dists[b_idx as usize])
                        .unwrap_or(std::cmp::Ordering::Equal)
                });
                for &culled_idx in &seg[max_per_cell..] {
                    out_mask[culled_idx as usize] = 0;
                }
            }
            seg_start = seg_end;
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn test_pool() -> rayon::ThreadPool {
        rayon::ThreadPoolBuilder::new()
            .num_threads(2)
            .build()
            .unwrap()
    }

    /// Simple axis-aligned viewing frustum looking down -Z from origin:
    /// x in [-100, 100], y in [-100, 100], z in [-100, -0.1].
    fn box_frustum_planes() -> [f32; 24] {
        [
            1.0, 0.0, 0.0, 100.0,   // x >= -100
            -1.0, 0.0, 0.0, 100.0,  // x <= 100
            0.0, 1.0, 0.0, 100.0,   // y >= -100
            0.0, -1.0, 0.0, 100.0,  // y <= 100
            0.0, 0.0, -1.0, -0.1,   // z <= -0.1 (in front of camera)
            0.0, 0.0, 1.0, 100.0,   // z >= -100
        ]
    }

    #[test]
    fn frustum_angular_shadow_and_crowd_density_culling_work_together() {
        let pool = test_pool();
        let mut scratch = RenderCullScratch::new();

        // 0: Behind camera (+Z) -> frustum culled
        // 1: Tiny distant entity at z=-80 (r=0.2 -> 0.2/80 = 0.0025 < 0.01) -> angular culled
        // 2..=11: 10 entities stacked in the same 2x2x2 cell around (0, 0, -20..-20.9) with max_per_cell=4
        // 12: Protected boss in same cell -> ALWAYS visible
        let mut pos_x = vec![0.0, 0.0];
        let mut pos_y = vec![0.0, 0.0];
        let mut pos_z = vec![10.0, -80.0];
        let mut radius = vec![0.6f32, 0.2f32];
        let mut flags = vec![RENDER_FLAG_HAS_SHADOW, RENDER_FLAG_HAS_SHADOW];

        for k in 0..10 {
            pos_x.push(0.2);
            pos_y.push(0.2);
            pos_z.push(-20.1 - (k as f64) * 0.05);
            radius.push(0.6);
            flags.push(RENDER_FLAG_HAS_SHADOW);
        }
        // Index 12: protected entity in same cell
        pos_x.push(0.2);
        pos_y.push(0.2);
        pos_z.push(-20.9);
        radius.push(0.6);
        flags.push(RENDER_FLAG_ALWAYS_VISIBLE | RENDER_FLAG_HAS_SHADOW);

        let n = pos_x.len();
        let mut out_mask = vec![0u32; n];
        let params = RenderCullParams {
            cam_x: 0.0,
            cam_y: 0.0,
            cam_z: 0.0,
            planes: box_frustum_planes(),
            max_dist: 96.0,
            shadow_max_dist: 16.0, // shadows culled at z=-20!
            min_angular_size: 0.01,
            close_protect_dist: 6.0,
            density_cell_size: 2.0,
            max_per_cell: 4,
        };

        let stats = cull_render_batch(
            &mut scratch,
            &RenderCullSoA {
                pos_x: &pos_x,
                pos_y: &pos_y,
                pos_z: &pos_z,
                radius: &radius,
                flags: &flags,
            },
            &mut out_mask,
            &params,
            &pool,
        );

        assert_eq!(out_mask[0], 0, "Behind camera must be frustum culled");
        assert_eq!(out_mask[1], 0, "Tiny distant entity must be angular culled");

        // Exactly 4 closest out of indices 2..12 remain visible (indices 2, 3, 4, 5).
        let cell_visible: usize = (2..12).filter(|&i| (out_mask[i] & OUT_VISIBLE) != 0).count();
        assert_eq!(cell_visible, 4);
        for i in 2..6 {
            assert_eq!(out_mask[i], OUT_VISIBLE, "Closest 4 must be visible with shadow culled");
        }
        // Protected entity 12 must ALWAYS remain visible.
        assert_eq!(out_mask[12], OUT_VISIBLE);

        // Total culled: 1 (frustum) + 1 (angular) + 6 (density) = 8; visible shadows culled = 5.
        assert_eq!(stats.culled_objects, 8);
        assert_eq!(stats.culled_shadows, 5);
    }
}
