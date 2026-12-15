use rayon::prelude::*;

/// Input SoA view for NuclearRadiation entity-to-entity proximity exposure.
pub struct RadiationSoA<'a> {
    pub recv_x: &'a [f64],
    pub recv_y: &'a [f64],
    pub recv_z: &'a [f64],
    pub recv_id: &'a [i32],
    pub src_x: &'a [f64],
    pub src_y: &'a [f64],
    pub src_z: &'a [f64],
    pub src_id: &'a [i32],
}

/// Output flat buffers storing all `(receiver_idx, source_idx, geom_factor)` pairs
/// within `max_radius`, where `geom_factor = 1.0 / (dist_sq + 1.0)`.
pub struct RadiationPairsOut<'a> {
    pub pair_recv_idx: &'a mut [i32],
    pub pair_src_idx: &'a mut [i32],
    pub pair_geom: &'a mut [f64],
}

/// Persistent reusable scratch memory for counting + scattering radiation pairs
/// without per-tick heap allocations.
#[derive(Default)]
pub struct RadiationScratch {
    recv_counts: Vec<u32>,
    recv_offsets: Vec<u32>,
}

impl RadiationScratch {
    pub fn new() -> Self {
        Self::default()
    }
}

/// Computes all exposed `(receiver, radioactive_source)` pairs within `max_radius`
/// using Rayon parallelism and contiguous SIMD-friendly loops.
///
/// Matches NuclearRadiation's exact distance check (`dist_sq <= max_radius^2`, `src_id != recv_id`)
/// and exact geometric attenuation factor `1.0 / (dist_sq + 1.0)`.
///
/// Returns the total number of exposed pairs found (capped to `output.pair_geom.len()`).
pub fn compute_radiation_proximity(
    scratch: &mut RadiationScratch,
    input: &RadiationSoA<'_>,
    output: &mut RadiationPairsOut<'_>,
    max_radius: f64,
    pool: &rayon::ThreadPool,
) -> usize {
    let recv_count = input.recv_x.len();
    let src_count = input.src_x.len();
    let max_pairs = output.pair_geom.len();

    if recv_count == 0 || src_count == 0 || max_pairs == 0 || !max_radius.is_finite() || max_radius <= 0.0 {
        return 0;
    }

    let max_r_sq = max_radius * max_radius;

    if scratch.recv_counts.len() < recv_count {
        scratch.recv_counts.resize(recv_count, 0);
        scratch.recv_offsets.resize(recv_count + 1, 0);
    }

    let counts = &mut scratch.recv_counts[..recv_count];
    let offsets = &mut scratch.recv_offsets[..=recv_count];

    // Phase 1: Count matching radioactive sources per receiver in parallel.
    let work = recv_count.saturating_mul(src_count);
    if work >= 1024 {
        pool.install(|| {
            counts
                .par_chunks_mut(64)
                .enumerate()
                .for_each(|(chunk_idx, chunk)| {
                    let base = chunk_idx * 64;
                    for (k, count_out) in chunk.iter_mut().enumerate() {
                        let r = base + k;
                        *count_out = count_sources_in_range(
                            input.recv_x[r],
                            input.recv_y[r],
                            input.recv_z[r],
                            input.recv_id[r],
                            input.src_x,
                            input.src_y,
                            input.src_z,
                            input.src_id,
                            max_r_sq,
                        );
                    }
                });
        });
    } else {
        for (r, count_out) in counts.iter_mut().enumerate() {
            *count_out = count_sources_in_range(
                input.recv_x[r],
                input.recv_y[r],
                input.recv_z[r],
                input.recv_id[r],
                input.src_x,
                input.src_y,
                input.src_z,
                input.src_id,
                max_r_sq,
            );
        }
    }

    // Phase 2: Exclusive prefix sum -> exact contiguous output offset per receiver.
    let mut total: usize = 0;
    for r in 0..recv_count {
        offsets[r] = total.min(max_pairs) as u32;
        total = total.saturating_add(counts[r] as usize);
    }
    let written_pairs = total.min(max_pairs);
    offsets[recv_count] = written_pairs as u32;

    if written_pairs == 0 {
        return 0;
    }

    // Phase 3: Scatter exposed `(recv_idx, src_idx, geom)` pairs directly into off-heap output buffers.
    // Writing sequentially into the already-filtered receivers (usually very few hits) avoids
    // atomic contention and keeps output strictly sorted by receiver index.
    let mut cursor = 0usize;
    for r in 0..recv_count {
        if counts[r] == 0 {
            continue;
        }
        let rx = input.recv_x[r];
        let ry = input.recv_y[r];
        let rz = input.recv_z[r];
        let rid = input.recv_id[r];

        for s in 0..src_count {
            if input.src_id[s] == rid {
                continue;
            }
            let dx = input.src_x[s] - rx;
            let dy = input.src_y[s] - ry;
            let dz = input.src_z[s] - rz;
            let dist_sq = dx * dx + dy * dy + dz * dz;
            if dist_sq <= max_r_sq {
                if cursor >= max_pairs {
                    return max_pairs;
                }
                output.pair_recv_idx[cursor] = r as i32;
                output.pair_src_idx[cursor] = s as i32;
                output.pair_geom[cursor] = 1.0 / (dist_sq + 1.0);
                cursor += 1;
            }
        }
    }

    cursor
}

/// SIMD-friendly inner loop counting how many active sources fall within `max_r_sq`
/// of a receiver's eye position.
#[inline(always)]
#[allow(clippy::too_many_arguments)]
fn count_sources_in_range(
    rx: f64,
    ry: f64,
    rz: f64,
    rid: i32,
    src_x: &[f64],
    src_y: &[f64],
    src_z: &[f64],
    src_id: &[i32],
    max_r_sq: f64,
) -> u32 {
    let mut hits: u32 = 0;
    let n = src_x.len();
    let full = n & !3;
    let mut s = 0;

    // 4-wide unrolled f64 loop for clean AVX2 / NEON auto-vectorization.
    while s < full {
        for k in 0..4 {
            let idx = s + k;
            let dx = src_x[idx] - rx;
            let dy = src_y[idx] - ry;
            let dz = src_z[idx] - rz;
            let dist_sq = dx * dx + dy * dy + dz * dz;
            let in_range = (dist_sq <= max_r_sq) & (src_id[idx] != rid);
            hits += in_range as u32;
        }
        s += 4;
    }

    while s < n {
        let dx = src_x[s] - rx;
        let dy = src_y[s] - ry;
        let dz = src_z[s] - rz;
        let dist_sq = dx * dx + dy * dy + dz * dz;
        let in_range = (dist_sq <= max_r_sq) & (src_id[s] != rid);
        hits += in_range as u32;
        s += 1;
    }

    hits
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
    fn radiation_proximity_matches_exact_inverse_square_and_excludes_self() {
        let pool = test_pool();
        let mut scratch = RadiationScratch::new();

        // Receivers: id=10 at origin (also source 0!), id=11 at (3, 4, 0) dist=5, id=12 at (100, 0, 0)
        let recv_x = [0.0, 3.0, 100.0];
        let recv_y = [64.0, 68.0, 64.0];
        let recv_z = [0.0, 0.0, 0.0];
        let recv_id = [10, 11, 12];

        // Sources: id=10 at origin, id=99 at (3, 68, 2) -> dist from id=11 is 2.0 (dist_sq=4.0)
        let src_x = [0.0, 3.0];
        let src_y = [64.0, 68.0];
        let src_z = [0.0, 2.0];
        let src_id = [10, 99];

        let mut pair_recv = [0i32; 16];
        let mut pair_src = [0i32; 16];
        let mut pair_geom = [0.0f64; 16];

        let count = compute_radiation_proximity(
            &mut scratch,
            &RadiationSoA {
                recv_x: &recv_x,
                recv_y: &recv_y,
                recv_z: &recv_z,
                recv_id: &recv_id,
                src_x: &src_x,
                src_y: &src_y,
                src_z: &src_z,
                src_id: &src_id,
            },
            &mut RadiationPairsOut {
                pair_recv_idx: &mut pair_recv,
                pair_src_idx: &mut pair_src,
                pair_geom: &mut pair_geom,
            },
            16.0,
            &pool,
        );

        // Receiver 0 (id=10) hits source 1 (id=99, dist_sq = 9 + 16 + 4 = 29 <= 256), skips self (src 0).
        // Receiver 1 (id=11) hits source 0 (dist_sq = 9 + 16 = 25) and source 1 (dist_sq = 4).
        // Receiver 2 (id=12) is out of range.
        assert_eq!(count, 3);
        assert_eq!(&pair_recv[..3], &[0, 1, 1]);
        assert_eq!(&pair_src[..3], &[1, 0, 1]);
        assert!((pair_geom[0] - 1.0 / 30.0).abs() < 1e-12);
        assert!((pair_geom[1] - 1.0 / 26.0).abs() < 1e-12);
        assert!((pair_geom[2] - 1.0 / 5.0).abs() < 1e-12);
    }
}
