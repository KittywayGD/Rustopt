use rayon::prelude::*;

const DIFF_CHUNK_SIZE: usize = 256;

/// Persistent reusable scratch buffers for AE2 storage amount diffing (zero per-tick allocations).
#[derive(Default)]
pub struct Ae2Scratch {
    chunk_dirty: Vec<u8>,
}

impl Ae2Scratch {
    pub fn new() -> Self {
        Self::default()
    }
}

/// Diffs `prev[0..count]` against `curr[0..count]` in parallel with SIMD-friendly 8-wide loops.
///
/// Post-conditions for every `i in 0..count`:
/// - `prev[i]` is updated to the new amount (`curr[i]`)
/// - `curr[i]` is pre-zeroed to `0` so Java does not need a separate clear pass on the next tick
/// - Every index where `old_prev != new_curr` is written into `out_ids` / `out_amounts`
///   (up to `out_ids.len()`).
///
/// Returns the number of changed entries written.
pub fn diff_storage_amounts(
    scratch: &mut Ae2Scratch,
    prev: &mut [i64],
    curr: &mut [i64],
    out_ids: &mut [i32],
    out_amounts: &mut [i64],
    pool: &rayon::ThreadPool,
) -> usize {
    let count = prev.len();
    debug_assert_eq!(count, curr.len());
    let max_out = out_ids.len().min(out_amounts.len());

    if count == 0 || max_out == 0 {
        return 0;
    }

    // Fast sequential SIMD path for smaller networks (avoids Rayon dispatch overhead).
    if count < 2048 {
        return diff_sequential(prev, curr, out_ids, out_amounts, max_out);
    }

    let num_chunks = count.div_ceil(DIFF_CHUNK_SIZE);
    if scratch.chunk_dirty.len() < num_chunks {
        scratch.chunk_dirty.resize(num_chunks, 0);
    }
    let dirty_flags = &mut scratch.chunk_dirty[..num_chunks];

    // Pass 1 (Parallel SIMD): detect whether each 256-entry chunk has any change.
    // Clean chunks are pre-zeroed immediately in the same L1 cache line so Pass 2 skips them!
    pool.install(|| {
        prev.par_chunks(DIFF_CHUNK_SIZE)
            .zip(curr.par_chunks_mut(DIFF_CHUNK_SIZE))
            .zip(dirty_flags.par_iter_mut())
            .for_each(|((p_chunk, c_chunk), dirty_out)| {
                let mut diff_acc: u64 = 0;
                let n = p_chunk.len();
                let full = n & !7;
                let mut i = 0;
                while i < full {
                    for k in 0..8 {
                        let idx = i + k;
                        diff_acc |= (p_chunk[idx] ^ c_chunk[idx]) as u64;
                    }
                    i += 8;
                }
                while i < n {
                    diff_acc |= (p_chunk[i] ^ c_chunk[i]) as u64;
                    i += 1;
                }

                if diff_acc == 0 {
                    // Zero changes in this entire 256-key chunk: clear `curr` in-place now.
                    c_chunk.fill(0);
                    *dirty_out = 0;
                } else {
                    *dirty_out = 1;
                }
            });
    });

    // Pass 2: visit only the rare dirty chunks to emit exact `(id, new_amount)` changes,
    // update `prev[i]`, and clear `curr[i]`.
    let mut written = 0usize;
    for (chunk_idx, &is_dirty) in dirty_flags.iter().enumerate() {
        if is_dirty == 0 {
            continue;
        }
        let start = chunk_idx * DIFF_CHUNK_SIZE;
        let end = (start + DIFF_CHUNK_SIZE).min(count);
        for i in start..end {
            let p = prev[i];
            let c = curr[i];
            curr[i] = 0;
            if p != c {
                prev[i] = c;
                if written < max_out {
                    out_ids[written] = i as i32;
                    out_amounts[written] = c;
                    written += 1;
                }
            }
        }
    }

    written
}

#[inline]
fn diff_sequential(
    prev: &mut [i64],
    curr: &mut [i64],
    out_ids: &mut [i32],
    out_amounts: &mut [i64],
    max_out: usize,
) -> usize {
    let count = prev.len();
    let mut written = 0usize;

    let full = count & !7;
    let mut i = 0;
    while i < full {
        // Fast 8-wide XOR check skips unchanged blocks without branching per element.
        let mut diff_acc: u64 = 0;
        for k in 0..8 {
            diff_acc |= (prev[i + k] ^ curr[i + k]) as u64;
        }
        if diff_acc == 0 {
            curr[i..i + 8].fill(0);
        } else {
            for k in 0..8 {
                let idx = i + k;
                let p = prev[idx];
                let c = curr[idx];
                curr[idx] = 0;
                if p != c {
                    prev[idx] = c;
                    if written < max_out {
                        out_ids[written] = idx as i32;
                        out_amounts[written] = c;
                        written += 1;
                    }
                }
            }
        }
        i += 8;
    }

    while i < count {
        let p = prev[i];
        let c = curr[i];
        curr[i] = 0;
        if p != c {
            prev[i] = c;
            if written < max_out {
                out_ids[written] = i as i32;
                out_amounts[written] = c;
                written += 1;
            }
        }
        i += 1;
    }

    written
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

    #[test]
    fn parallel_diff_detects_adds_updates_and_removals_and_zeroes_curr() {
        let pool = test_pool();
        let mut scratch = Ae2Scratch::new();
        let n = 5000;

        let mut prev = vec![100i64; n];
        let mut curr = vec![100i64; n];

        // Mutate 3 distinct keys across different chunks: add, modify, remove (drop to 0).
        prev[17] = 0;
        curr[17] = 42; // added

        curr[2049] = 999; // updated

        curr[4999] = 0; // removed

        let mut out_ids = vec![0i32; n];
        let mut out_amounts = vec![0i64; n];

        let changed = diff_storage_amounts(
            &mut scratch,
            &mut prev,
            &mut curr,
            &mut out_ids,
            &mut out_amounts,
            &pool,
        );

        assert_eq!(changed, 3);
        assert_eq!(&out_ids[..3], &[17, 2049, 4999]);
        assert_eq!(&out_amounts[..3], &[42, 999, 0]);

        // Verify `prev` updated in-place and `curr` completely zeroed for next tick.
        assert_eq!(prev[17], 42);
        assert_eq!(prev[2049], 999);
        assert_eq!(prev[4999], 0);
        assert!(curr.iter().all(|&v| v == 0));

        // Second pass with identical values must report 0 changes.
        curr.copy_from_slice(&prev);
        let changed2 = diff_storage_amounts(
            &mut scratch,
            &mut prev,
            &mut curr,
            &mut out_ids,
            &mut out_amounts,
            &pool,
        );
        assert_eq!(changed2, 0);
        assert!(curr.iter().all(|&v| v == 0));
    }
}
