pub mod ae2_storage;
pub mod ai_throttle;
pub mod chunk_priority;
pub mod item_merge;
pub mod physics;
pub mod radiation;
pub mod render_cull;
pub mod spatial_grid;

use std::panic::{AssertUnwindSafe, catch_unwind};
use std::sync::{Mutex, OnceLock};
use std::time::Instant;

use jni::JNIEnv;
use jni::objects::{JByteBuffer, JClass};
use jni::sys::{jfloat, jint, jlong};

use crate::ae2_storage::{Ae2Scratch, diff_storage_amounts};
use crate::ai_throttle::{AiThrottleParams, AiThrottleSoA, compute_ai_throttle};
use crate::chunk_priority::{ChunkPriorityParams, ChunkPriorityScratch, prioritize_chunks};
use crate::item_merge::find_spatial_merge_pairs;
use crate::physics::{EntitySoA, OutputSoA, PhysicsParams, compute_entity_physics};
use crate::radiation::{RadiationPairsOut, RadiationScratch, RadiationSoA, compute_radiation_proximity};
use crate::render_cull::{RenderCullParams, RenderCullScratch, RenderCullSoA, cull_render_batch};
use crate::spatial_grid::SpatialGrid;

struct EngineState {
    pool: rayon::ThreadPool,
    thread_count: usize,
    grid: SpatialGrid,
    rad_scratch: RadiationScratch,
    ae2_scratch: Ae2Scratch,
    render_scratch: RenderCullScratch,
    chunk_scratch: ChunkPriorityScratch,
    merge_grid: SpatialGrid,
}

static ENGINE: OnceLock<Mutex<Option<EngineState>>> = OnceLock::new();

fn engine_mutex() -> &'static Mutex<Option<EngineState>> {
    ENGINE.get_or_init(|| Mutex::new(None))
}

fn resolve_thread_count(requested: i32) -> usize {
    if requested > 0 {
        (requested as usize).clamp(1, 64)
    } else {
        let cores = std::thread::available_parallelism()
            .map(|n| n.get())
            .unwrap_or(2);
        // Reserve one core for the Minecraft main server thread and JVM GC.
        cores.saturating_sub(1).clamp(1, 32)
    }
}

fn build_engine_state(requested_threads: i32) -> Result<EngineState, String> {
    let thread_count = resolve_thread_count(requested_threads);
    let pool = rayon::ThreadPoolBuilder::new()
        .num_threads(thread_count)
        .thread_name(|idx| format!("rustopt-worker-{idx}"))
        .build()
        .map_err(|e| e.to_string())?;

    Ok(EngineState {
        pool,
        thread_count,
        grid: SpatialGrid::new(),
        rad_scratch: RadiationScratch::new(),
        ae2_scratch: Ae2Scratch::new(),
        render_scratch: RenderCullScratch::new(),
        chunk_scratch: ChunkPriorityScratch::new(),
        merge_grid: SpatialGrid::new(),
    })
}

/// Validates that a raw Java address is non-null, properly aligned for `T`,
/// and does not wrap the address space for `count` elements.
#[inline]
unsafe fn slice_from_raw<'a, T>(addr: jlong, count: usize) -> Option<&'a [T]> {
    if addr <= 0 || count == 0 {
        return None;
    }
    let ptr = addr as usize as *const T;
    if !(ptr as usize).is_multiple_of(std::mem::align_of::<T>()) {
        return None;
    }
    let byte_len = count.checked_mul(std::mem::size_of::<T>())?;
    if byte_len > isize::MAX as usize {
        return None;
    }
    Some(unsafe { std::slice::from_raw_parts(ptr, count) })
}

/// Validates that a raw Java address is non-null, properly aligned for `T`,
/// and does not wrap the address space for `count` elements.
#[inline]
unsafe fn slice_from_raw_mut<'a, T>(addr: jlong, count: usize) -> Option<&'a mut [T]> {
    if addr <= 0 || count == 0 {
        return None;
    }
    let ptr = addr as usize as *mut T;
    if !(ptr as usize).is_multiple_of(std::mem::align_of::<T>()) {
        return None;
    }
    let byte_len = count.checked_mul(std::mem::size_of::<T>())?;
    if byte_len > isize::MAX as usize {
        return None;
    }
    Some(unsafe { std::slice::from_raw_parts_mut(ptr, count) })
}

/// Extracts the base native memory address of a `java.nio.DirectByteBuffer`.
/// Called ONCE on allocation or resize — never on the per-tick hot path.
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_rustopt_nativebridge_NativeBridge_getDirectBufferAddress<'local>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    buffer: JByteBuffer<'local>,
) -> jlong {
    catch_unwind(AssertUnwindSafe(|| {
        if buffer.is_null() {
            return 0;
        }
        match env.get_direct_buffer_address(&buffer) {
            Ok(ptr) if !ptr.is_null() => ptr as usize as jlong,
            _ => 0,
        }
    }))
    .unwrap_or(0)
}

/// Initializes or reconfigures the dedicated Rayon worker pool and persistent spatial grid.
/// Returns the active worker thread count, or `-1` on failure.
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_rustopt_nativebridge_NativeBridge_initEngine<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    requested_threads: jint,
) -> jint {
    catch_unwind(AssertUnwindSafe(|| {
        let mut guard = match engine_mutex().lock() {
            Ok(g) => g,
            Err(poisoned) => poisoned.into_inner(),
        };

        let target = resolve_thread_count(requested_threads);
        if let Some(existing) = guard.as_ref()
            && existing.thread_count == target
        {
            return existing.thread_count as jint;
        }

        match build_engine_state(requested_threads) {
            Ok(state) => {
                let count = state.thread_count as jint;
                *guard = Some(state);
                count
            }
            Err(_) => -1,
        }
    }))
    .unwrap_or(-1)
}

/// Returns the active Rayon worker thread count, or `0` if not initialized.
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_rustopt_nativebridge_NativeBridge_getActiveThreadCount<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
) -> jint {
    catch_unwind(AssertUnwindSafe(|| {
        let guard = match engine_mutex().lock() {
            Ok(g) => g,
            Err(poisoned) => poisoned.into_inner(),
        };
        guard.as_ref().map(|s| s.thread_count as jint).unwrap_or(0)
    }))
    .unwrap_or(0)
}

/// Releases native scratch memory and shuts down the Rayon thread pool cleanly.
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_rustopt_nativebridge_NativeBridge_shutdownEngine<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
) {
    let _ = catch_unwind(AssertUnwindSafe(|| {
        let mut guard = match engine_mutex().lock() {
            Ok(g) => g,
            Err(poisoned) => poisoned.into_inner(),
        };
        *guard = None;
    }));
}

/// Executes the parallel 3D spatial hash broadphase and entity repulsion kernel over
/// 64-byte-aligned off-heap Structure-of-Arrays buffers.
///
/// Returns elapsed compute time in nanoseconds, or `-1` on invalid pointers / error.
#[unsafe(no_mangle)]
#[allow(clippy::too_many_arguments)]
pub extern "system" fn Java_com_rustopt_nativebridge_NativeBridge_stepEntityPhysics<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    count: jint,
    pos_x_ptr: jlong,
    pos_y_ptr: jlong,
    pos_z_ptr: jlong,
    vel_x_ptr: jlong,
    vel_y_ptr: jlong,
    vel_z_ptr: jlong,
    radius_ptr: jlong,
    height_ptr: jlong,
    flags_ptr: jlong,
    out_dx_ptr: jlong,
    out_dy_ptr: jlong,
    out_dz_ptr: jlong,
    out_neighbors_ptr: jlong,
    cell_size: jfloat,
    push_strength: jfloat,
    damping: jfloat,
    max_impulse: jfloat,
) -> jlong {
    catch_unwind(AssertUnwindSafe(|| {
        if count <= 0 {
            return 0;
        }
        let n = count as usize;

        // Validate every pointer before creating slices.
        // All buffers are allocated as distinct DirectByteBuffer slabs in Java,
        // guaranteeing non-aliasing between inputs and mutable outputs.
        let (pos_x, pos_y, pos_z, vel_x, vel_y, vel_z, radius, height, flags) = unsafe {
            let Some(pos_x) = slice_from_raw::<f64>(pos_x_ptr, n) else { return -1; };
            let Some(pos_y) = slice_from_raw::<f64>(pos_y_ptr, n) else { return -1; };
            let Some(pos_z) = slice_from_raw::<f64>(pos_z_ptr, n) else { return -1; };
            let Some(vel_x) = slice_from_raw::<f32>(vel_x_ptr, n) else { return -1; };
            let Some(vel_y) = slice_from_raw::<f32>(vel_y_ptr, n) else { return -1; };
            let Some(vel_z) = slice_from_raw::<f32>(vel_z_ptr, n) else { return -1; };
            let Some(radius) = slice_from_raw::<f32>(radius_ptr, n) else { return -1; };
            let Some(height) = slice_from_raw::<f32>(height_ptr, n) else { return -1; };
            let Some(flags) = slice_from_raw::<u32>(flags_ptr, n) else { return -1; };
            (pos_x, pos_y, pos_z, vel_x, vel_y, vel_z, radius, height, flags)
        };

        let (out_dx, out_dy, out_dz, out_neighbors) = unsafe {
            let Some(out_dx) = slice_from_raw_mut::<f32>(out_dx_ptr, n) else { return -1; };
            let Some(out_dy) = slice_from_raw_mut::<f32>(out_dy_ptr, n) else { return -1; };
            let Some(out_dz) = slice_from_raw_mut::<f32>(out_dz_ptr, n) else { return -1; };
            let Some(out_neighbors) = slice_from_raw_mut::<u32>(out_neighbors_ptr, n) else { return -1; };
            (out_dx, out_dy, out_dz, out_neighbors)
        };

        let start = Instant::now();

        let mut guard = match engine_mutex().lock() {
            Ok(g) => g,
            Err(poisoned) => poisoned.into_inner(),
        };

        if guard.is_none() {
            match build_engine_state(0) {
                Ok(state) => *guard = Some(state),
                Err(_) => return -1,
            }
        }

        let Some(state) = guard.as_mut() else {
            return -1;
        };

        let input = EntitySoA {
            pos_x,
            pos_y,
            pos_z,
            vel_x,
            vel_y,
            vel_z,
            radius,
            height,
            flags,
        };
        let mut output = OutputSoA {
            out_dx,
            out_dy,
            out_dz,
            out_neighbors,
        };
        let params = PhysicsParams {
            cell_size: if cell_size.is_finite() && cell_size > 0.0 { cell_size } else { 2.0 },
            push_strength: if push_strength.is_finite() && push_strength >= 0.0 {
                push_strength
            } else {
                0.05
            },
            damping: if damping.is_finite() && damping >= 0.0 { damping } else { 0.0 },
            max_impulse: if max_impulse.is_finite() && max_impulse > 0.0 {
                max_impulse
            } else {
                1.5
            },
        };

        compute_entity_physics(&mut state.grid, &input, &mut output, params, &state.pool);

        start.elapsed().as_nanos().min(jlong::MAX as u128) as jlong
    }))
    .unwrap_or(-1)
}

/// Computes exposed `(receiver, radioactive_source)` pairs and exact inverse-square geometric
/// factors `1.0 / (dist_sq + 1.0)` in parallel for optional NuclearRadiation acceleration.
///
/// Returns the number of written pairs (`>= 0`), or `-1` on invalid pointers / error.
#[unsafe(no_mangle)]
#[allow(clippy::too_many_arguments)]
pub extern "system" fn Java_com_rustopt_nativebridge_NativeBridge_computeRadiationProximity<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    recv_count: jint,
    src_count: jint,
    max_pairs: jint,
    recv_x_ptr: jlong,
    recv_y_ptr: jlong,
    recv_z_ptr: jlong,
    recv_id_ptr: jlong,
    src_x_ptr: jlong,
    src_y_ptr: jlong,
    src_z_ptr: jlong,
    src_id_ptr: jlong,
    out_pair_recv_ptr: jlong,
    out_pair_src_ptr: jlong,
    out_pair_geom_ptr: jlong,
    max_radius: jni::sys::jdouble,
) -> jint {
    catch_unwind(AssertUnwindSafe(|| {
        if recv_count <= 0 || src_count <= 0 || max_pairs <= 0 {
            return 0;
        }
        let rn = recv_count as usize;
        let sn = src_count as usize;
        let mp = max_pairs as usize;

        let (recv_x, recv_y, recv_z, recv_id, src_x, src_y, src_z, src_id) = unsafe {
            let Some(recv_x) = slice_from_raw::<f64>(recv_x_ptr, rn) else { return -1; };
            let Some(recv_y) = slice_from_raw::<f64>(recv_y_ptr, rn) else { return -1; };
            let Some(recv_z) = slice_from_raw::<f64>(recv_z_ptr, rn) else { return -1; };
            let Some(recv_id) = slice_from_raw::<i32>(recv_id_ptr, rn) else { return -1; };
            let Some(src_x) = slice_from_raw::<f64>(src_x_ptr, sn) else { return -1; };
            let Some(src_y) = slice_from_raw::<f64>(src_y_ptr, sn) else { return -1; };
            let Some(src_z) = slice_from_raw::<f64>(src_z_ptr, sn) else { return -1; };
            let Some(src_id) = slice_from_raw::<i32>(src_id_ptr, sn) else { return -1; };
            (recv_x, recv_y, recv_z, recv_id, src_x, src_y, src_z, src_id)
        };

        let (pair_recv_idx, pair_src_idx, pair_geom) = unsafe {
            let Some(pair_recv_idx) = slice_from_raw_mut::<i32>(out_pair_recv_ptr, mp) else { return -1; };
            let Some(pair_src_idx) = slice_from_raw_mut::<i32>(out_pair_src_ptr, mp) else { return -1; };
            let Some(pair_geom) = slice_from_raw_mut::<f64>(out_pair_geom_ptr, mp) else { return -1; };
            (pair_recv_idx, pair_src_idx, pair_geom)
        };

        let mut guard = match engine_mutex().lock() {
            Ok(g) => g,
            Err(poisoned) => poisoned.into_inner(),
        };

        if guard.is_none() {
            match build_engine_state(0) {
                Ok(state) => *guard = Some(state),
                Err(_) => return -1,
            }
        }

        let Some(state) = guard.as_mut() else {
            return -1;
        };

        let written = compute_radiation_proximity(
            &mut state.rad_scratch,
            &RadiationSoA {
                recv_x,
                recv_y,
                recv_z,
                recv_id,
                src_x,
                src_y,
                src_z,
                src_id,
            },
            &mut RadiationPairsOut {
                pair_recv_idx,
                pair_src_idx,
                pair_geom,
            },
            max_radius,
            &state.pool,
        );

        written.min(jint::MAX as usize) as jint
    }))
    .unwrap_or(-1)
}

/// Diffs AE2 storage stack counts (`prev` vs `curr`) in parallel with SIMD-friendly loops,
/// updates `prev` in-place, pre-zeroes `curr` for the next tick, and writes only changed
/// `(key_id, new_amount)` pairs into the output buffers.
///
/// Returns the number of changed entries (`>= 0`), or `-1` on invalid pointers / error.
#[unsafe(no_mangle)]
#[allow(clippy::too_many_arguments)]
pub extern "system" fn Java_com_rustopt_nativebridge_NativeBridge_diffStorageAmounts<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    count: jint,
    max_out: jint,
    prev_ptr: jlong,
    curr_ptr: jlong,
    out_ids_ptr: jlong,
    out_amounts_ptr: jlong,
) -> jint {
    catch_unwind(AssertUnwindSafe(|| {
        if count <= 0 || max_out <= 0 {
            return 0;
        }
        let n = count as usize;
        let mo = max_out as usize;

        let (prev, curr, out_ids, out_amounts) = unsafe {
            let Some(prev) = slice_from_raw_mut::<i64>(prev_ptr, n) else { return -1; };
            let Some(curr) = slice_from_raw_mut::<i64>(curr_ptr, n) else { return -1; };
            let Some(out_ids) = slice_from_raw_mut::<i32>(out_ids_ptr, mo) else { return -1; };
            let Some(out_amounts) = slice_from_raw_mut::<i64>(out_amounts_ptr, mo) else { return -1; };
            (prev, curr, out_ids, out_amounts)
        };

        let mut guard = match engine_mutex().lock() {
            Ok(g) => g,
            Err(poisoned) => poisoned.into_inner(),
        };

        if guard.is_none() {
            match build_engine_state(0) {
                Ok(state) => *guard = Some(state),
                Err(_) => return -1,
            }
        }

        let Some(state) = guard.as_mut() else {
            return -1;
        };

        let changed = diff_storage_amounts(
            &mut state.ae2_scratch,
            prev,
            curr,
            out_ids,
            out_amounts,
            &state.pool,
        );

        changed.min(jint::MAX as usize) as jint
    }))
    .unwrap_or(-1)
}

/// Runs parallel SIMD frustum, distance, angular-size, shadow-distance, and optional
/// 3D crowd-density culling for client rendering (entities or BlockEntities).
///
/// Returns packed `jlong`: `(culled_objects << 32) | (culled_shadows & 0xFFFF_FFFF)`,
/// or `-1` on invalid pointers / error.
#[unsafe(no_mangle)]
#[allow(clippy::too_many_arguments)]
pub extern "system" fn Java_com_rustopt_nativebridge_NativeBridge_cullRenderBatch<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    count: jint,
    pos_x_ptr: jlong,
    pos_y_ptr: jlong,
    pos_z_ptr: jlong,
    radius_ptr: jlong,
    flags_ptr: jlong,
    planes_ptr: jlong,
    out_mask_ptr: jlong,
    cam_x: jni::sys::jdouble,
    cam_y: jni::sys::jdouble,
    cam_z: jni::sys::jdouble,
    max_dist: jfloat,
    shadow_max_dist: jfloat,
    min_angular_size: jfloat,
    close_protect_dist: jfloat,
    density_cell_size: jfloat,
    max_per_cell: jint,
) -> jlong {
    catch_unwind(AssertUnwindSafe(|| {
        if count <= 0 {
            return 0;
        }
        let n = count as usize;

        let (pos_x, pos_y, pos_z, radius, flags, planes_slice, out_mask) = unsafe {
            let Some(pos_x) = slice_from_raw::<f64>(pos_x_ptr, n) else { return -1; };
            let Some(pos_y) = slice_from_raw::<f64>(pos_y_ptr, n) else { return -1; };
            let Some(pos_z) = slice_from_raw::<f64>(pos_z_ptr, n) else { return -1; };
            let Some(radius) = slice_from_raw::<f32>(radius_ptr, n) else { return -1; };
            let Some(flags) = slice_from_raw::<u32>(flags_ptr, n) else { return -1; };
            let Some(planes_slice) = slice_from_raw::<f32>(planes_ptr, 24) else { return -1; };
            let Some(out_mask) = slice_from_raw_mut::<u32>(out_mask_ptr, n) else { return -1; };
            (pos_x, pos_y, pos_z, radius, flags, planes_slice, out_mask)
        };

        let mut planes = [0.0f32; 24];
        planes.copy_from_slice(planes_slice);

        let mut guard = match engine_mutex().lock() {
            Ok(g) => g,
            Err(poisoned) => poisoned.into_inner(),
        };

        if guard.is_none() {
            match build_engine_state(0) {
                Ok(state) => *guard = Some(state),
                Err(_) => return -1,
            }
        }

        let Some(state) = guard.as_mut() else {
            return -1;
        };

        let params = RenderCullParams {
            cam_x,
            cam_y,
            cam_z,
            planes,
            max_dist: if max_dist.is_finite() && max_dist > 0.0 { max_dist } else { 96.0 },
            shadow_max_dist: if shadow_max_dist.is_finite() && shadow_max_dist >= 0.0 {
                shadow_max_dist
            } else {
                16.0
            },
            min_angular_size: if min_angular_size.is_finite() && min_angular_size >= 0.0 {
                min_angular_size
            } else {
                0.0
            },
            close_protect_dist: if close_protect_dist.is_finite() && close_protect_dist >= 0.0 {
                close_protect_dist
            } else {
                6.0
            },
            density_cell_size: if density_cell_size.is_finite() && density_cell_size > 0.0 {
                density_cell_size
            } else {
                0.0
            },
            max_per_cell: max_per_cell.max(0) as u32,
        };

        let stats = cull_render_batch(
            &mut state.render_scratch,
            &RenderCullSoA {
                pos_x,
                pos_y,
                pos_z,
                radius,
                flags,
            },
            out_mask,
            &params,
            &state.pool,
        );

        ((stats.culled_objects as jlong) << 32) | (stats.culled_shadows as jlong & 0xFFFF_FFFF)
    }))
    .unwrap_or(-1)
}

/// Prioritizes pending chunks to send to a player using distance + camera view direction,
/// always including immediate chunks within `immediate_radius` first without throttling.
///
/// Writes selected indices into `out_indices_ptr` and returns the count `K`, or `-1` on error.
#[unsafe(no_mangle)]
#[allow(clippy::too_many_arguments)]
pub extern "system" fn Java_com_rustopt_nativebridge_NativeBridge_prioritizeChunks<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    count: jint,
    max_to_select: jint,
    max_out: jint,
    chunk_x_ptr: jlong,
    chunk_z_ptr: jlong,
    out_indices_ptr: jlong,
    player_cx: jint,
    player_cz: jint,
    look_x: jfloat,
    look_z: jfloat,
    look_bias: jfloat,
    immediate_radius: jfloat,
) -> jint {
    catch_unwind(AssertUnwindSafe(|| {
        if count <= 0 || max_to_select <= 0 || max_out <= 0 {
            return 0;
        }
        let n = count as usize;
        let mo = max_out as usize;

        let (chunk_x, chunk_z, out_indices) = unsafe {
            let Some(chunk_x) = slice_from_raw::<i32>(chunk_x_ptr, n) else { return -1; };
            let Some(chunk_z) = slice_from_raw::<i32>(chunk_z_ptr, n) else { return -1; };
            let Some(out_indices) = slice_from_raw_mut::<i32>(out_indices_ptr, mo) else { return -1; };
            (chunk_x, chunk_z, out_indices)
        };

        let mut guard = match engine_mutex().lock() {
            Ok(g) => g,
            Err(poisoned) => poisoned.into_inner(),
        };

        if guard.is_none() {
            match build_engine_state(0) {
                Ok(state) => *guard = Some(state),
                Err(_) => return -1,
            }
        }

        let Some(state) = guard.as_mut() else {
            return -1;
        };

        let params = ChunkPriorityParams {
            player_cx,
            player_cz,
            look_x: if look_x.is_finite() { look_x } else { 0.0 },
            look_z: if look_z.is_finite() { look_z } else { 0.0 },
            look_bias: if look_bias.is_finite() { look_bias } else { 1.5 },
            immediate_radius: if immediate_radius.is_finite() { immediate_radius } else { 3.0 },
            max_to_select: max_to_select as usize,
        };

        let selected = prioritize_chunks(
            &mut state.chunk_scratch,
            chunk_x,
            chunk_z,
            out_indices,
            &params,
            &state.pool,
        );

        selected.min(jint::MAX as usize) as jint
    }))
    .unwrap_or(-1)
}

/// Evaluates distance-based Mob AI throttling in parallel across Rayon threads.
/// Writes `out_skip[i] = 1` for mobs whose `serverAiStep()` should be skipped on this tick.
///
/// Returns the total number of mobs throttled, or `-1` on invalid pointers / error.
#[unsafe(no_mangle)]
#[allow(clippy::too_many_arguments)]
pub extern "system" fn Java_com_rustopt_nativebridge_NativeBridge_computeAiThrottle<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    mob_count: jint,
    player_count: jint,
    mob_x_ptr: jlong,
    mob_y_ptr: jlong,
    mob_z_ptr: jlong,
    mob_id_ptr: jlong,
    mob_flags_ptr: jlong,
    player_x_ptr: jlong,
    player_y_ptr: jlong,
    player_z_ptr: jlong,
    out_skip_ptr: jlong,
    near_dist: jfloat,
    far_dist: jfloat,
    mid_interval: jint,
    far_interval: jint,
    game_time: jlong,
) -> jint {
    catch_unwind(AssertUnwindSafe(|| {
        if mob_count <= 0 {
            return 0;
        }
        let mn = mob_count as usize;
        let pn = player_count.max(0) as usize;

        let (mob_x, mob_y, mob_z, mob_id, mob_flags, out_skip) = unsafe {
            let Some(mob_x) = slice_from_raw::<f64>(mob_x_ptr, mn) else { return -1; };
            let Some(mob_y) = slice_from_raw::<f64>(mob_y_ptr, mn) else { return -1; };
            let Some(mob_z) = slice_from_raw::<f64>(mob_z_ptr, mn) else { return -1; };
            let Some(mob_id) = slice_from_raw::<i32>(mob_id_ptr, mn) else { return -1; };
            let Some(mob_flags) = slice_from_raw::<u32>(mob_flags_ptr, mn) else { return -1; };
            let Some(out_skip) = slice_from_raw_mut::<u32>(out_skip_ptr, mn) else { return -1; };
            (mob_x, mob_y, mob_z, mob_id, mob_flags, out_skip)
        };

        let (player_x, player_y, player_z): (&[f64], &[f64], &[f64]) = if pn > 0 {
            unsafe {
                let Some(px) = slice_from_raw::<f64>(player_x_ptr, pn) else { return -1; };
                let Some(py) = slice_from_raw::<f64>(player_y_ptr, pn) else { return -1; };
                let Some(pz) = slice_from_raw::<f64>(player_z_ptr, pn) else { return -1; };
                (px, py, pz)
            }
        } else {
            (&[], &[], &[])
        };

        let mut guard = match engine_mutex().lock() {
            Ok(g) => g,
            Err(poisoned) => poisoned.into_inner(),
        };

        if guard.is_none() {
            match build_engine_state(0) {
                Ok(state) => *guard = Some(state),
                Err(_) => return -1,
            }
        }

        let Some(state) = guard.as_mut() else {
            return -1;
        };

        let params = AiThrottleParams {
            near_dist: if near_dist.is_finite() && near_dist >= 0.0 { near_dist } else { 32.0 },
            far_dist: if far_dist.is_finite() && far_dist >= 0.0 { far_dist } else { 64.0 },
            mid_interval: mid_interval.max(1) as u32,
            far_interval: far_interval.max(1) as u32,
            game_time,
        };

        let skipped = compute_ai_throttle(
            &AiThrottleSoA {
                mob_x,
                mob_y,
                mob_z,
                mob_id,
                mob_flags,
                player_x,
                player_y,
                player_z,
            },
            out_skip,
            &params,
            &state.pool,
        );

        skipped.min(jint::MAX as usize) as jint
    }))
    .unwrap_or(-1)
}

/// Finds O(N) spatial merge candidate pairs `(a, b)` for `ItemEntity` or `ExperienceOrb`
/// sharing identical `type_key` within `merge_radius`.
///
/// Returns the number of pairs written, or `-1` on invalid pointers / error.
#[unsafe(no_mangle)]
#[allow(clippy::too_many_arguments)]
pub extern "system" fn Java_com_rustopt_nativebridge_NativeBridge_findSpatialMergePairs<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    count: jint,
    max_pairs: jint,
    pos_x_ptr: jlong,
    pos_y_ptr: jlong,
    pos_z_ptr: jlong,
    type_key_ptr: jlong,
    out_a_ptr: jlong,
    out_b_ptr: jlong,
    merge_radius: jfloat,
) -> jint {
    catch_unwind(AssertUnwindSafe(|| {
        if count <= 1 || max_pairs <= 0 {
            return 0;
        }
        let n = count as usize;
        let mp = max_pairs as usize;

        let (pos_x, pos_y, pos_z, type_key, out_a, out_b) = unsafe {
            let Some(pos_x) = slice_from_raw::<f64>(pos_x_ptr, n) else { return -1; };
            let Some(pos_y) = slice_from_raw::<f64>(pos_y_ptr, n) else { return -1; };
            let Some(pos_z) = slice_from_raw::<f64>(pos_z_ptr, n) else { return -1; };
            let Some(type_key) = slice_from_raw::<i64>(type_key_ptr, n) else { return -1; };
            let Some(out_a) = slice_from_raw_mut::<i32>(out_a_ptr, mp) else { return -1; };
            let Some(out_b) = slice_from_raw_mut::<i32>(out_b_ptr, mp) else { return -1; };
            (pos_x, pos_y, pos_z, type_key, out_a, out_b)
        };

        let mut guard = match engine_mutex().lock() {
            Ok(g) => g,
            Err(poisoned) => poisoned.into_inner(),
        };

        if guard.is_none() {
            match build_engine_state(0) {
                Ok(state) => *guard = Some(state),
                Err(_) => return -1,
            }
        }

        let Some(state) = guard.as_mut() else {
            return -1;
        };

        let pairs = find_spatial_merge_pairs(
            &mut state.merge_grid,
            pos_x,
            pos_y,
            pos_z,
            type_key,
            out_a,
            out_b,
            merge_radius,
            &state.pool,
        );

        pairs.min(jint::MAX as usize) as jint
    }))
    .unwrap_or(-1)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn raw_pointer_validation_rejects_null_and_zero_count() {
        let data = [1.0f64, 2.0, 3.0];
        let ptr = data.as_ptr() as usize as jlong;

        unsafe {
            assert!(slice_from_raw::<f64>(0, 3).is_none());
            assert!(slice_from_raw::<f64>(-1, 3).is_none());
            assert!(slice_from_raw::<f64>(ptr, 0).is_none());
            assert!(slice_from_raw::<f64>(ptr + 1, 2).is_none()); // unaligned for f64
            let valid = slice_from_raw::<f64>(ptr, 3).unwrap();
            assert_eq!(valid, &[1.0, 2.0, 3.0]);
        }
    }
}
