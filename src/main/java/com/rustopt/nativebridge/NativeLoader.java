package com.rustopt.nativebridge;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Locale;

/**
 * Multi-platform native library extractor and loader with SHA-256 caching.
 *
 * <p>Detects {@code os.name} and {@code os.arch}, locates the bundled binary under
 * {@code /natives/<os>-<arch>/}, verifies its SHA-256 digest against the cached copy in the
 * temporary directory to avoid redundant disk writes across launches, and calls
 * {@link System#load(String)}. Any failure degrades gracefully without crashing the JVM.
 */
public final class NativeLoader {
    private static final Logger LOGGER = LoggerFactory.getLogger("RustOpt/NativeLoader");
    private static final String LIB_BASE_NAME = "rustopt_native";

    private static volatile boolean attempted = false;
    private static volatile boolean loaded = false;
    private static volatile String detectedPlatform = "unknown";
    private static volatile String failureReason = null;
    private static volatile Path loadedPath = null;

    private NativeLoader() {
    }

    /**
     * Attempts to extract and load the native library for the host OS/architecture.
     * Safe to call multiple times; subsequent calls return the cached load status.
     *
     * @return {@code true} if the native library is loaded and ready for JNI calls
     */
    public static synchronized boolean load() {
        if (attempted) {
            return loaded;
        }
        attempted = true;

        Platform platform = detectPlatform();
        if (platform == null) {
            String os = System.getProperty("os.name", "unknown");
            String arch = System.getProperty("os.arch", "unknown");
            detectedPlatform = os + " / " + arch;
            failureReason = "Unsupported OS or CPU architecture (" + detectedPlatform + ")";
            LOGGER.warn("[RustOpt] {}. Offloading disabled; falling back to vanilla simulation.", failureReason);
            return false;
        }

        detectedPlatform = platform.id();
        String resourcePath = "/natives/" + platform.id() + "/" + platform.fileName();

        try (InputStream in = NativeLoader.class.getResourceAsStream(resourcePath)) {
            if (in == null) {
                failureReason = "Bundled native binary not found in JAR at " + resourcePath;
                LOGGER.warn("[RustOpt] {}. Offloading disabled; falling back to vanilla simulation.", failureReason);
                return false;
            }

            byte[] binaryBytes = in.readAllBytes();
            String expectedSha256 = sha256Hex(binaryBytes);

            Path cacheDir = Path.of(
                    System.getProperty("java.io.tmpdir"),
                    "rustopt-natives",
                    platform.id()
            );
            Files.createDirectories(cacheDir);

            // Include a short hash prefix in the filename to prevent Windows file-lock
            // collisions when upgrading mod versions while another instance is running.
            String cachedName = expectedSha256.substring(0, 12) + "-" + platform.fileName();
            Path targetFile = cacheDir.resolve(cachedName);

            if (!matchesSha256(targetFile, expectedSha256)) {
                Path stagingFile = Files.createTempFile(cacheDir, "rustopt-stage-", ".tmp");
                try {
                    Files.write(stagingFile, binaryBytes);
                    try {
                        Files.move(
                                stagingFile,
                                targetFile,
                                StandardCopyOption.REPLACE_EXISTING,
                                StandardCopyOption.ATOMIC_MOVE
                        );
                    } catch (IOException atomicUnsupported) {
                        Files.move(stagingFile, targetFile, StandardCopyOption.REPLACE_EXISTING);
                    }
                } finally {
                    Files.deleteIfExists(stagingFile);
                }
                LOGGER.info("[RustOpt] Extracted native library for {} (SHA-256: {}...)",
                        platform.id(), expectedSha256.substring(0, 12));
            } else {
                LOGGER.debug("[RustOpt] Reusing verified cached native library at {}", targetFile);
            }

            System.load(targetFile.toAbsolutePath().toString());
            loadedPath = targetFile.toAbsolutePath();
            loaded = true;
            failureReason = null;
            LOGGER.info("[RustOpt] Successfully loaded Rust native core for {}.", platform.id());
            return true;
        } catch (UnsatisfiedLinkError | IOException | RuntimeException ex) {
            failureReason = ex.getClass().getSimpleName() + ": " + ex.getMessage();
            LOGGER.warn("[RustOpt] Failed to load native library for {} ({}). Falling back to vanilla simulation.",
                    platform.id(), failureReason, ex);
            loaded = false;
            return false;
        }
    }

    public static boolean isLoaded() {
        return loaded;
    }

    public static String getDetectedPlatform() {
        return detectedPlatform;
    }

    public static String getFailureReason() {
        return failureReason;
    }

    public static Path getLoadedPath() {
        return loadedPath;
    }

    private static boolean matchesSha256(Path file, String expectedHex) {
        if (!Files.isRegularFile(file)) {
            return false;
        }
        try {
            byte[] existing = Files.readAllBytes(file);
            return expectedHex.equals(sha256Hex(existing));
        } catch (IOException ex) {
            return false;
        }
    }

    private static String sha256Hex(byte[] data) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(data));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 MessageDigest unavailable in JVM", ex);
        }
    }

    private static Platform detectPlatform() {
        String osRaw = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        String archRaw = System.getProperty("os.arch", "").toLowerCase(Locale.ROOT);

        String os;
        String fileName;
        if (osRaw.contains("win")) {
            os = "windows";
            fileName = LIB_BASE_NAME + ".dll";
        } else if (osRaw.contains("mac") || osRaw.contains("darwin")) {
            os = "macos";
            fileName = "lib" + LIB_BASE_NAME + ".dylib";
        } else if (osRaw.contains("linux") || osRaw.contains("nix") || osRaw.contains("nux")) {
            os = "linux";
            fileName = "lib" + LIB_BASE_NAME + ".so";
        } else {
            return null;
        }

        String arch;
        if (archRaw.equals("amd64") || archRaw.equals("x86_64") || archRaw.equals("x64")) {
            arch = "x86_64";
        } else if (archRaw.equals("aarch64") || archRaw.equals("arm64")) {
            arch = "aarch64";
        } else {
            return null;
        }

        return new Platform(os + "-" + arch, fileName);
    }

    private record Platform(String id, String fileName) {
    }
}
