use rayon::prelude::*;

/// Flat 3D Spatial Hash Grid designed for O(N) entity broadphase with zero heap
/// allocations per tick once capacity has warmed up.
///
/// Layout:
/// - Entities are mapped to integer 3D grid cells `(cx, cy, cz)`.
/// - Each cell is hashed into a power-of-two bucket table (`table_size`).
/// - Counting sort + exclusive prefix sum packs all entity indices contiguously
///   into `sorted_indices`, grouped by hash bucket.
/// - Exact cell coordinates are stored in `entity_cells` so lookups reject
///   distant hash-bucket collisions in O(1) without floating-point math.
pub struct SpatialGrid {
    cell_counts: Vec<u32>,
    cell_offsets: Vec<u32>,
    cell_cursor: Vec<u32>,
    entity_cells: Vec<(i32, i32, i32)>,
    entity_hashes: Vec<u32>,
    sorted_indices: Vec<u32>,
    table_mask: usize,
    inv_cell_size: f64,
}

impl Default for SpatialGrid {
    fn default() -> Self {
        Self::new()
    }
}

impl SpatialGrid {
    /// Creates an empty grid. Buffers grow lazily and are reused across ticks.
    pub fn new() -> Self {
        Self {
            cell_counts: Vec::new(),
            cell_offsets: Vec::new(),
            cell_cursor: Vec::new(),
            entity_cells: Vec::new(),
            entity_hashes: Vec::new(),
            sorted_indices: Vec::new(),
            table_mask: 0,
            inv_cell_size: 0.5,
        }
    }

    /// Teschner spatial hash mixed with a Murmur3 avalanche finalizer to minimize
    /// bucket clustering on flat Minecraft worlds (constant Y planes).
    #[inline(always)]
    pub fn hash_cell(cx: i32, cy: i32, cz: i32) -> u32 {
        let mut h = (cx as u32).wrapping_mul(73_856_093)
            ^ (cy as u32).wrapping_mul(19_349_663)
            ^ (cz as u32).wrapping_mul(83_492_791);
        h ^= h >> 16;
        h = h.wrapping_mul(0x85eb_ca6b);
        h ^= h >> 13;
        h = h.wrapping_mul(0xc2b2_ae35);
        h ^ (h >> 16)
    }

    /// Rebuilds the flat grid in-place for `pos_x.len()` entities.
    /// Does not allocate once internal vectors reach the required capacity.
    pub fn build(
        &mut self,
        pos_x: &[f64],
        pos_y: &[f64],
        pos_z: &[f64],
        cell_size: f32,
        pool: &rayon::ThreadPool,
    ) {
        let count = pos_x.len();
        debug_assert_eq!(count, pos_y.len());
        debug_assert_eq!(count, pos_z.len());

        let safe_cell_size = (cell_size as f64).clamp(0.5, 16.0);
        let inv_cell_size = 1.0 / safe_cell_size;
        self.inv_cell_size = inv_cell_size;

        if count == 0 {
            self.entity_cells.clear();
            self.entity_hashes.clear();
            self.sorted_indices.clear();
            return;
        }

        // Load factor <= 0.5 for fast bucket scans; power-of-two size for bitmasking.
        let required_table = count.saturating_mul(2).next_power_of_two().max(1024);
        if self.cell_counts.len() < required_table {
            self.cell_counts.resize(required_table, 0);
            self.cell_offsets.resize(required_table + 1, 0);
            self.cell_cursor.resize(required_table, 0);
        }
        let table_size = self.cell_counts.len();
        let table_mask = table_size - 1;
        self.table_mask = table_mask;

        // Resize per-entity scratch arrays without shrinking existing capacity.
        self.entity_cells.resize(count, (0, 0, 0));
        self.entity_hashes.resize(count, 0);
        self.sorted_indices.resize(count, 0);

        // Phase 1: Compute integer cell coordinates and bucket indices.
        if count >= 1024 {
            pool.install(|| {
                self.entity_cells
                    .par_iter_mut()
                    .zip(self.entity_hashes.par_iter_mut())
                    .enumerate()
                    .for_each(|(i, (cell_out, hash_out))| {
                        let cx = (pos_x[i] * inv_cell_size).floor() as i32;
                        let cy = (pos_y[i] * inv_cell_size).floor() as i32;
                        let cz = (pos_z[i] * inv_cell_size).floor() as i32;
                        *cell_out = (cx, cy, cz);
                        *hash_out = (Self::hash_cell(cx, cy, cz) as usize & table_mask) as u32;
                    });
            });
        } else {
            for i in 0..count {
                let cx = (pos_x[i] * inv_cell_size).floor() as i32;
                let cy = (pos_y[i] * inv_cell_size).floor() as i32;
                let cz = (pos_z[i] * inv_cell_size).floor() as i32;
                self.entity_cells[i] = (cx, cy, cz);
                self.entity_hashes[i] = (Self::hash_cell(cx, cy, cz) as usize & table_mask) as u32;
            }
        }

        // Phase 2: Zero bucket counts (memset) and accumulate histogram.
        self.cell_counts.fill(0);
        for &bucket in &self.entity_hashes[..count] {
            self.cell_counts[bucket as usize] += 1;
        }

        // Phase 3: Exclusive prefix sum -> bucket start offsets.
        let mut running: u32 = 0;
        for b in 0..table_size {
            self.cell_offsets[b] = running;
            self.cell_cursor[b] = running;
            running += self.cell_counts[b];
        }
        self.cell_offsets[table_size] = running;

        // Phase 4: Scatter entity indices into contiguous bucket slices.
        for (idx, &bucket) in self.entity_hashes[..count].iter().enumerate() {
            let b = bucket as usize;
            let dst = self.cell_cursor[b] as usize;
            self.sorted_indices[dst] = idx as u32;
            self.cell_cursor[b] = (dst + 1) as u32;
        }
    }

    /// Returns the entity cell coordinates computed during the latest `build`.
    #[inline(always)]
    pub fn entity_cell(&self, idx: usize) -> (i32, i32, i32) {
        self.entity_cells[idx]
    }

    /// Returns the slice of entity indices mapped to the hash bucket of `(cx, cy, cz)`.
    /// Callers must check `self.entity_cell(j) == (cx, cy, cz)` to discard hash collisions.
    #[inline(always)]
    pub fn bucket_slice(&self, cx: i32, cy: i32, cz: i32) -> &[u32] {
        let bucket = (Self::hash_cell(cx, cy, cz) as usize) & self.table_mask;
        let start = self.cell_offsets[bucket] as usize;
        let end = self.cell_offsets[bucket + 1] as usize;
        &self.sorted_indices[start..end]
    }

    #[cfg(test)]
    pub fn capacities(&self) -> (usize, usize) {
        (self.cell_counts.capacity(), self.sorted_indices.capacity())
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
    fn grid_groups_colocated_entities_and_reuses_memory() {
        let pool = test_pool();
        let mut grid = SpatialGrid::new();

        let px = vec![0.1, 0.5, 100.2, 100.4, -50.0];
        let py = vec![64.0, 64.2, 64.0, 64.5, 10.0];
        let pz = vec![0.3, 0.7, 200.1, 200.9, -50.0];

        grid.build(&px, &py, &pz, 2.0, &pool);
        let caps_after_first = grid.capacities();

        // Entities 0 and 1 share cell (0, 32, 0).
        assert_eq!(grid.entity_cell(0), (0, 32, 0));
        assert_eq!(grid.entity_cell(1), (0, 32, 0));
        let slice = grid.bucket_slice(0, 32, 0);
        assert!(slice.contains(&0));
        assert!(slice.contains(&1));

        // Rebuilding with equal or smaller count must not reallocate.
        grid.build(&px, &py, &pz, 2.0, &pool);
        assert_eq!(grid.capacities(), caps_after_first);
    }

    #[test]
    fn grid_handles_large_negative_and_positive_coordinates() {
        let pool = test_pool();
        let mut grid = SpatialGrid::new();

        let px = vec![-29_999_000.5, -29_999_000.2, 29_999_000.1];
        let py = vec![-60.0, -59.5, 319.0];
        let pz = vec![12_345_678.2, 12_345_678.4, -12_345_678.9];

        grid.build(&px, &py, &pz, 2.0, &pool);
        assert_eq!(grid.entity_cell(0), grid.entity_cell(1));
        let (cx, cy, cz) = grid.entity_cell(0);
        let bucket = grid.bucket_slice(cx, cy, cz);
        assert!(bucket.contains(&0));
        assert!(bucket.contains(&1));
    }
}
