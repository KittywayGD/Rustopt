use crate::spatial_grid::SpatialGrid;

/// Finds candidate spatial merge pairs `(a, b)` with `a < b` where:
/// - `type_key[a] == type_key[b]` (same Item identity or same ExperienceOrb value)
/// - 3D Euclidean distance `<= merge_radius`
///
/// Uses a persistent flat 3D `SpatialGrid` for O(N) broadphase with zero per-tick
/// heap allocations once warmed up. Writes up to `max_pairs` index pairs into
/// `out_a` and `out_b` and returns the number of pairs written.
#[allow(clippy::too_many_arguments)]
pub fn find_spatial_merge_pairs(
    grid: &mut SpatialGrid,
    pos_x: &[f64],
    pos_y: &[f64],
    pos_z: &[f64],
    type_key: &[i64],
    out_a: &mut [i32],
    out_b: &mut [i32],
    merge_radius: f32,
    pool: &rayon::ThreadPool,
) -> usize {
    let count = pos_x.len();
    let max_pairs = out_a.len().min(out_b.len());
    if count <= 1 || max_pairs == 0 || !merge_radius.is_finite() || merge_radius <= 0.0 {
        return 0;
    }

    let safe_radius = merge_radius.clamp(0.25, 6.0);
    let r_sq = (safe_radius as f64) * (safe_radius as f64);

    // Cell size >= merge_radius guarantees all candidates within merge_radius lie in the 3x3x3 neighborhood.
    grid.build(pos_x, pos_y, pos_z, safe_radius.max(0.75), pool);

    let mut written = 0usize;

    for i in 0..count {
        let px = pos_x[i];
        let py = pos_y[i];
        let pz = pos_z[i];
        let key_i = type_key[i];
        let (cx, cy, cz) = grid.entity_cell(i);

        for oy in -1..=1 {
            let ncy = cy.wrapping_add(oy);
            for oz in -1..=1 {
                let ncz = cz.wrapping_add(oz);
                for ox in -1..=1 {
                    let ncx = cx.wrapping_add(ox);
                    let bucket = grid.bucket_slice(ncx, ncy, ncz);

                    for &j_u32 in bucket {
                        let j = j_u32 as usize;
                        // Emit each undirected pair once (i < j) and require matching type key.
                        if j <= i || type_key[j] != key_i {
                            continue;
                        }
                        if grid.entity_cell(j) != (ncx, ncy, ncz) {
                            continue;
                        }

                        let dx = pos_x[j] - px;
                        let dy = pos_y[j] - py;
                        let dz = pos_z[j] - pz;
                        let dist_sq = dx * dx + dy * dy + dz * dz;
                        if dist_sq <= r_sq {
                            out_a[written] = i as i32;
                            out_b[written] = j as i32;
                            written += 1;
                            if written >= max_pairs {
                                return written;
                            }
                        }
                    }
                }
            }
        }
    }

    written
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

    #[test]
    fn finds_same_type_nearby_pairs_and_ignores_different_types_or_distant_items() {
        let pool = test_pool();
        let mut grid = SpatialGrid::new();

        // 0 & 1: same type (100), 0.8 blocks apart -> MATCH
        // 2: different type (200), 0.2 blocks away -> IGNORE
        // 3: same type (100), 5.0 blocks away -> IGNORE (radius=1.5)
        // 4: same type (200), 1.0 block from 2 -> MATCH (2, 4)
        let px = [0.0, 0.8, 0.2, 5.0, 1.2];
        let py = [64.0; 5];
        let pz = [0.0; 5];
        let keys = [100, 100, 200, 100, 200];

        let mut out_a = [0i32; 16];
        let mut out_b = [0i32; 16];

        let pairs = find_spatial_merge_pairs(
            &mut grid, &px, &py, &pz, &keys, &mut out_a, &mut out_b, 1.5, &pool,
        );

        assert_eq!(pairs, 2);
        let found: Vec<(i32, i32)> = (0..pairs).map(|k| (out_a[k], out_b[k])).collect();
        assert!(found.contains(&(0, 1)));
        assert!(found.contains(&(2, 4)));
    }
}
