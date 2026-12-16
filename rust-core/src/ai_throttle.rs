use rayon::prelude::*;

/// Input flag: mob must always run full 20 Hz AI (boss, named, tamed, in combat, hurt, in water, etc.).
pub const AI_FLAG_PROTECTED: u32 = 1 << 0;

pub struct AiThrottleSoA<'a> {
    pub mob_x: &'a [f64],
    pub mob_y: &'a [f64],
    pub mob_z: &'a [f64],
    pub mob_id: &'a [i32],
    pub mob_flags: &'a [u32],
    pub player_x: &'a [f64],
    pub player_y: &'a [f64],
    pub player_z: &'a [f64],
}

#[derive(Clone, Copy, Debug)]
pub struct AiThrottleParams {
    /// Distance (blocks) below which mobs always run full 20 Hz AI.
    pub near_dist: f32,
    /// Distance (blocks) above which mobs drop to `far_interval` (e.g. 5 Hz).
    pub far_dist: f32,
    /// Tick interval in `[near_dist, far_dist)` (e.g. `2` = 10 Hz).
    pub mid_interval: u32,
    /// Tick interval at `>= far_dist` (e.g. `4` = 5 Hz).
    pub far_interval: u32,
    /// Current server `gameTime` used for deterministic staggered phasing.
    pub game_time: i64,
}

/// Evaluates distance to the nearest player for every mob in parallel and writes
/// `out_skip[i] = 1` if mob `i` should skip `Mob#serverAiStep()` on this tick.
///
/// Returns the total number of mobs scheduled to skip AI this tick.
pub fn compute_ai_throttle(
    input: &AiThrottleSoA<'_>,
    out_skip: &mut [u32],
    params: &AiThrottleParams,
    pool: &rayon::ThreadPool,
) -> usize {
    let mob_count = input.mob_x.len();
    if mob_count == 0 {
        return 0;
    }

    let near_sq = (params.near_dist.max(0.0) as f64).powi(2);
    let far_sq = (params.far_dist.max(params.near_dist) as f64).powi(2);
    let mid_int = params.mid_interval.max(1) as u64;
    let far_int = params.far_interval.max(1) as u64;
    let gt = params.game_time as u64;
    let p_count = input.player_x.len();

    let eval_mob = |i: usize| -> u32 {
        if (input.mob_flags[i] & AI_FLAG_PROTECTED) != 0 {
            return 0;
        }

        let interval = if p_count == 0 {
            far_int
        } else {
            let mx = input.mob_x[i];
            let my = input.mob_y[i];
            let mz = input.mob_z[i];
            let mut min_d_sq = f64::INFINITY;

            for p in 0..p_count {
                let dx = input.player_x[p] - mx;
                let dy = input.player_y[p] - my;
                let dz = input.player_z[p] - mz;
                let d_sq = dx * dx + dy * dy + dz * dz;
                if d_sq < min_d_sq {
                    min_d_sq = d_sq;
                }
            }

            if min_d_sq < near_sq {
                1
            } else if min_d_sq < far_sq {
                mid_int
            } else {
                far_int
            }
        };

        if interval <= 1 {
            0
        } else {
            let phase = (input.mob_id[i] as u32 as u64).wrapping_add(gt) % interval;
            u32::from(phase != 0)
        }
    };

    if mob_count >= 256 {
        pool.install(|| {
            out_skip
                .par_chunks_mut(64)
                .enumerate()
                .map(|(chunk_idx, chunk)| {
                    let base = chunk_idx * 64;
                    let mut skipped = 0usize;
                    for (k, slot) in chunk.iter_mut().enumerate() {
                        let s = eval_mob(base + k);
                        *slot = s;
                        skipped += s as usize;
                    }
                    skipped
                })
                .sum()
        })
    } else {
        let mut skipped = 0usize;
        for (i, slot) in out_skip.iter_mut().enumerate() {
            let s = eval_mob(i);
            *slot = s;
            skipped += s as usize;
        }
        skipped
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

    #[test]
    fn throttles_distant_mobs_and_protects_near_and_flagged_mobs() {
        let pool = test_pool();

        // Player at origin (0, 64, 0)
        // 0: near mob (10 blocks) -> always 0 (20 Hz)
        // 1: mid mob (45 blocks, id=1) -> interval 2 (skips on even ticks, runs on odd ticks)
        // 2: far mob (90 blocks, id=2) -> interval 4 (runs when (2+t)%4==0)
        // 3: far PROTECTED boss (90 blocks, id=3) -> always 0 (20 Hz)
        let mob_x = [10.0, 45.0, 90.0, 90.0];
        let mob_y = [64.0; 4];
        let mob_z = [0.0; 4];
        let mob_id = [0, 1, 2, 3];
        let mob_flags = [0, 0, 0, AI_FLAG_PROTECTED];
        let px = [0.0];
        let py = [64.0];
        let pz = [0.0];

        let mut runs = [0u32; 4];
        for tick in 0..8 {
            let mut out_skip = [0u32; 4];
            compute_ai_throttle(
                &AiThrottleSoA {
                    mob_x: &mob_x,
                    mob_y: &mob_y,
                    mob_z: &mob_z,
                    mob_id: &mob_id,
                    mob_flags: &mob_flags,
                    player_x: &px,
                    player_y: &py,
                    player_z: &pz,
                },
                &mut out_skip,
                &AiThrottleParams {
                    near_dist: 32.0,
                    far_dist: 64.0,
                    mid_interval: 2,
                    far_interval: 4,
                    game_time: tick,
                },
                &pool,
            );
            for i in 0..4 {
                if out_skip[i] == 0 {
                    runs[i] += 1;
                }
            }
        }

        assert_eq!(runs[0], 8, "Near mob must run all 8/8 ticks");
        assert_eq!(runs[1], 4, "Mid mob must run 4/8 ticks (10 Hz)");
        assert_eq!(runs[2], 2, "Far mob must run 2/8 ticks (5 Hz)");
        assert_eq!(runs[3], 8, "Protected far boss must run all 8/8 ticks");
    }
}
