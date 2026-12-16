use rayon::prelude::*;

/// Persistent reusable scratch buffers for zero-allocation directional chunk prioritization.
#[derive(Default)]
pub struct ChunkPriorityScratch {
    scored: Vec<(f32, u32)>,
}

impl ChunkPriorityScratch {
    pub fn new() -> Self {
        Self::default()
    }
}

#[derive(Clone, Copy, Debug)]
pub struct ChunkPriorityParams {
    pub player_cx: i32,
    pub player_cz: i32,
    /// Normalized horizontal look vector `(look_x, look_z)`. Zero vector disables directional bias.
    pub look_x: f32,
    pub look_z: f32,
    /// Directional penalty for chunks behind the player (`0.0` = isotropic, `1.5` = strong forward bias).
    pub look_bias: f32,
    /// Chunks within `immediate_radius` (Chebyshev/Euclidean) are always prioritized first and never throttled.
    pub immediate_radius: f32,
    /// Desired maximum chunks to select (expanded automatically if more immediate chunks exist).
    pub max_to_select: usize,
}

/// Scores pending chunks by distance + camera view direction, guarantees all immediate chunks
/// within `immediate_radius` are included first, and selects the top `K` indices in O(N)
/// using `select_nth_unstable_by` without per-tick heap allocations.
///
/// Writes the selected input indices into `out_indices` in ascending priority order
/// (highest priority first) and returns `K`.
pub fn prioritize_chunks(
    scratch: &mut ChunkPriorityScratch,
    chunk_x: &[i32],
    chunk_z: &[i32],
    out_indices: &mut [i32],
    params: &ChunkPriorityParams,
    pool: &rayon::ThreadPool,
) -> usize {
    let count = chunk_x.len();
    debug_assert_eq!(count, chunk_z.len());
    let max_out = out_indices.len();

    if count == 0 || max_out == 0 || params.max_to_select == 0 {
        return 0;
    }

    if scratch.scored.len() < count {
        scratch.scored.resize(count, (0.0, 0));
    }

    let pcx = params.player_cx;
    let pcz = params.player_cz;
    let look_bias = params.look_bias.clamp(0.0, 4.0);
    let imm_r_sq = (params.immediate_radius.max(0.0)) * (params.immediate_radius.max(0.0));

    // Normalize horizontal look direction safely.
    let look_len_sq = params.look_x * params.look_x + params.look_z * params.look_z;
    let (lx, lz, use_dir) = if look_len_sq > 1e-6 && look_bias > 0.0 {
        let inv = 1.0 / look_len_sq.sqrt();
        (params.look_x * inv, params.look_z * inv, true)
    } else {
        (0.0, 0.0, false)
    };

    let scored = &mut scratch.scored[..count];

    let eval_score = |i: usize| -> (f32, u32) {
        let dx = (chunk_x[i] - pcx) as f32;
        let dz = (chunk_z[i] - pcz) as f32;
        let dist_sq = dx * dx + dz * dz;

        if dist_sq <= imm_r_sq {
            // Immediate chunks around the player always receive negative priority scores
            // so they sort ahead of all distant chunks and bypass throttling.
            return (-1_000_000.0 + dist_sq, i as u32);
        }

        let score = if use_dir {
            let inv_dist = 1.0 / dist_sq.sqrt();
            let dot = (dx * lx + dz * lz) * inv_dist; // +1 ahead, -1 behind
            let dir_weight = 1.0 + look_bias * 0.5 * (1.0 - dot);
            dist_sq * dir_weight
        } else {
            dist_sq
        };

        (score, i as u32)
    };

    if count >= 512 {
        pool.install(|| {
            scored
                .par_chunks_mut(64)
                .enumerate()
                .for_each(|(chunk_idx, slice)| {
                    let base = chunk_idx * 64;
                    for (k, slot) in slice.iter_mut().enumerate() {
                        *slot = eval_score(base + k);
                    }
                });
        });
    } else {
        for (i, slot) in scored.iter_mut().enumerate() {
            *slot = eval_score(i);
        }
    }

    // Count immediate chunks so they are never throttled by `max_to_select`.
    let immediate_count = scored.iter().filter(|&&(s, _)| s < 0.0).count();
    let target_k = params.max_to_select.max(immediate_count).min(count).min(max_out);

    let cmp = |a: &(f32, u32), b: &(f32, u32)| {
        a.0.partial_cmp(&b.0)
            .unwrap_or(std::cmp::Ordering::Equal)
            .then_with(|| a.1.cmp(&b.1))
    };

    if target_k < count {
        // O(N) linear-time partial selection of the top `target_k` chunks.
        scored.select_nth_unstable_by(target_k, cmp);
    }

    // Sort only the selected `target_k` chunks so closest-in-front chunks are sent first.
    let top = &mut scored[..target_k];
    top.sort_unstable_by(cmp);

    for (k, &(_, orig_idx)) in top.iter().enumerate() {
        out_indices[k] = orig_idx as i32;
    }

    target_k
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
    fn prioritizes_immediate_chunks_then_forward_chunks_over_behind_chunks() {
        let pool = test_pool();
        let mut scratch = ChunkPriorityScratch::new();

        // Player at (0, 0) looking towards +Z (look_x = 0, look_z = 1)
        // 0: behind at (0, -6)  dist=6
        // 1: ahead  at (0, +8)  dist=8 -> with look_bias=1.5: behind=36*2.5=90, ahead=64*1.0=64 -> ahead wins!
        // 2: immediate at (1, -1) dist=sqrt(2) <= 3 -> ALWAYS first!
        // 3: far behind at (0, -20)
        // 4: immediate at (0, 0) dist=0 -> ALWAYS very first!
        let cx = [0, 0, 1, 0, 0];
        let cz = [-6, 8, -1, -20, 0];
        let mut out = [0i32; 5];

        let params = ChunkPriorityParams {
            player_cx: 0,
            player_cz: 0,
            look_x: 0.0,
            look_z: 1.0,
            look_bias: 1.5,
            immediate_radius: 3.0,
            max_to_select: 3,
        };

        let k = prioritize_chunks(&mut scratch, &cx, &cz, &mut out, &params, &pool);
        assert_eq!(k, 3);
        assert_eq!(out[0], 4, "(0, 0) immediate chunk must be first");
        assert_eq!(out[1], 2, "(1, -1) immediate chunk must be second");
        assert_eq!(out[2], 1, "Forward chunk (0, +8) must beat closer behind chunk (0, -6)");
    }

    #[test]
    fn expands_selection_when_more_immediate_chunks_than_quota() {
        let pool = test_pool();
        let mut scratch = ChunkPriorityScratch::new();

        // 5 immediate chunks within radius 3, quota = 2 -> must still return all 5 immediate chunks!
        let cx = [0, 1, -1, 0, 0, 15];
        let cz = [0, 0, 0, 1, -1, 15];
        let mut out = [0i32; 6];

        let params = ChunkPriorityParams {
            player_cx: 0,
            player_cz: 0,
            look_x: 1.0,
            look_z: 0.0,
            look_bias: 1.5,
            immediate_radius: 3.0,
            max_to_select: 2,
        };

        let k = prioritize_chunks(&mut scratch, &cx, &cz, &mut out, &params, &pool);
        assert_eq!(k, 5, "All 5 immediate chunks must bypass quota throttling");
        assert!(!out[..5].contains(&5), "Distant chunk (15, 15) must not be selected");
    }
}
