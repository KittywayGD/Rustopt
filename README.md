# RustOpt — Accélération Native Rust (SIMD + Multithreading) pour Minecraft 1.21.1 (NeoForge)

**RustOpt** est un mod d'optimisation **Serveur (TPS / MSPT) et Client (FPS)** pour **Minecraft 1.21.1 (NeoForge)** qui déporte les calculs lourds de simulation et de culling vers une bibliothèque native compilée en **Rust** (`cdylib`), exploitant le vrai multithreading (**Rayon**) et la vectorisation **SIMD** — **sans aucun argument JVM requis** côté joueur (Java 21 LTS standard, 100 % compatible Client et Serveur Dédié, universel Windows / Linux / macOS x86_64 & ARM64).

---

## Benchmarks réels (Spatial Ascension — 733 entités, avec Lithium déjà actif)

| Scénario (`/tick query`) | RustOpt **OFF** (Lithium seul) | RustOpt **ON** (Rust SIMD + Rayon) | Gain |
| :--- | :---: | :---: | :---: |
| **MSPT moyen** *(cible < 50 ms = 20 TPS)* | `55.2 ms` | **`14.6 ms`** | **−73.6 % (3.8× plus rapide)** |
| **P50 (médiane)** | `53.1 ms` | **`14.1 ms`** | **−39.0 ms** |
| **P95** | `72.4 ms` | **`16.9 ms`** | **−55.5 ms (4.3× plus rapide)** |
| **Collisions `LivingEntity#pushEntities` (Spark)** | `44.4 %` (`13 272 ms / 30 s`) | **`2.18 %`** (`652 ms / 30 s`) | **~20.3× plus rapide** |

---

## Comment ça marche sous le capot ?

Minecraft (`ServerLevel`, `Entity`, `LevelRenderer`…) n'est **pas thread-safe** : un thread externe ne doit jamais modifier directement des objets Java du jeu ni appeler OpenGL hors du `Render thread`. RustOpt applique donc strictement un pipeline en **3 phases** :

```text
  [Thread Principal Java]             [Pool de Threads Rust (Rayon + SIMD)]             [Thread Principal Java]
  ┌─────────────────────┐             ┌───────────────────────────────────┐             ┌─────────────────────┐
  │    1. SNAPSHOT      │  Pointeurs  │            2. COMPUTE             │  Résultats  │   3. APPLY DELTAS   │
  │  Écriture des états │ ──────────► │  Grille spatiale 3D plate O(N) +  │ ──────────► │  Application propre │
  │  en RAM off-heap    │  alignés    │  Frustum/LOD SIMD sur N cœurs CPU │  off-heap   │  via Entity#push(), │
  │  (DirectByteBuffer) │  64 octets  │  sans toucher à aucun objet Java  │  zéro-copie │  visibilité & AE2   │
  └─────────────────────┘             └───────────────────────────────────┘             └─────────────────────┘
```

### Pourquoi c'est rapide, sûr et « zéro-config » ?
- **Java 21 LTS pur (JNI + `ByteBuffer.allocateDirect`) :** n'utilise ni `java.lang.foreign` (qui demanderait `--enable-preview`), ni `LWJGL MemoryUtil` (absent des serveurs dédiés NeoForge).
- **Mémoire *off-heap* alignée sur 64 octets en Structure of Arrays (SoA) :** les tableaux contigus sont invisibles pour le Garbage Collector Java et alignés sur les lignes de cache CPU / vecteurs AVX-512 & NEON. L'adresse brute n'est extraite via JNI qu'**une seule fois** à l'allocation ou lors d'un agrandissement.
- **Sûreté FFI & Stabilité JVM :** chaque point d'entrée Rust (`#[unsafe(no_mangle)] pub extern "system"`) est protégé par `std::panic::catch_unwind` (un `panic!` Rust ne peut jamais tuer la JVM) et valide tous les pointeurs avant tout accès mémoire.
- **Fallback gracieux & packaging universel :** au démarrage (`@Mod`), `NativeLoader` détecte `os.name`/`os.arch` (`windows`, `linux`, `macos` × `x86_64`, `aarch64`), extrait le binaire avec vérification **SHA-256**, puis appelle `System.load()`. Sur une plateforme non supportée, RustOpt se désactive proprement sans crasher.

---

## Les 7 accélérateurs inclus

### 1. Collisions & répulsion d'entités — Serveur (Vanilla + tous les mods)
En vanilla, chaque `LivingEntity` appelle `pushEntities()` et teste ses voisins : dans un enclos ou une ferme à mobs, le coût explose en **$O(N^2)$**.
- **Ce que fait RustOpt :** dès que le nombre d'entités éligibles atteint `minEntitiesThreshold` (défaut : `256`), `ServerLevelMixin` lance le pipeline Rust (grille de hachage spatial 3D plate construite **sans allocation heap par tick** + répulsion exacte `Entity#push` en parallèle via Rayon), puis `LivingEntityMixin` court-circuite `pushEntities()` en $O(1)$ uniquement pour les entités traitées.
- **Compatibilité modpacks :** préserve `maxEntityCramming`, et exclut automatiquement (via `ClassValue`) les entités moddées qui redéfinissent `doPush(Entity)`, les véhicules et les règles d'équipe personnalisées.

### 2. Culling de rendu client SIMD — FPS (Client uniquement, compatible Sodium / Iris / EntityCulling)
*Mixins strictement dans la section `"client"` : jamais chargés sur Serveur Dédié, et laissent intactes les passes d'ombres Iris.*
- **Problème résolu :** *EntityCulling* ne masque que ce qui est derrière un mur opaque ; face à une ferme à mobs ou une salle de machines tech en ligne de vue directe, le jeu soumet des centaines de *draw calls* OpenGL coûteux à chaque frame.
- **Ce que fait RustOpt (`render_cull.rs`) :**
  - **Frustum 6 plans + Distance + Taille projetée à l'écran (Rust SIMD + Rayon) :** coupe les entités hors-champ ou trop petites à l'écran (`rayon / distance < minAngularSize`) au-delà de `closeProtectDistance`.
  - **Smart Crowd-Density Budget (grille 3D Rust) :** dans les cellules 2×2×2 surpeuplées (ex. fosse à 500 moutons), conserve les `maxEntitiesPerCell` plus proches de la caméra *(tout en gardant toujours les joueurs, boss, véhicules et mobs nommés)* → même rendu visuel, jusqu'à **10× moins de draw calls**.
  - **Culling des ombres d'entités au sol (`renderShadow`)** au-delà de `shadowMaxDistance`.
  - **Culling des BlockEntities** par distance & frustum (les balises / portails `shouldRenderOffScreen` sont toujours conservés).
  - **Culling des particules (`SingleQuadParticle`)** par distance, frustum et budget max par frame (100 % sans conflit avec Sodium/Iris).

### 3. Chunkloading directionnel & lissage de rafale (`chunk_priority.rs` + `PlayerChunkSenderMixin`)
- **Problème résolu :** dans Minecraft 1.21.1, en solo (`memoryConnection == true`), `PlayerChunkSender#collectChunksToSend` désactive le limiteur `batchQuota` et envoie des centaines de chunks d'un coup sur une seule frame (provoquant des freezes FPS lors d'une hausse de Render Distance ou en vol), tout en triant en spirale aveugle (75 % derrière le dos du joueur) via des `Stream<Long>` boxés.
- **Ce que fait RustOpt :**
  - Score tous les chunks en attente en Rust SIMD (`O(N)` partial selection, zéro `Stream<Long>`) selon **`distance²` + direction de ton regard** → les chunks **devant ta caméra** chargent en priorité absolue.
  - Garantit que tous les chunks immédiats (`≤ 3` chunks autour du joueur) passent sans aucun délai.
  - Lisse les rafales en solo (`soloMaxChunksPerTick = 16` par défaut) pour éliminer les freezes de décodage et de rebuild Sodium.

### 4. Throttling d'IA des mobs par distance — Serveur (`ai_throttle.rs` + `MobMixin`)
- Calcule en parallèle (Rust SIMD + Rayon) la distance exacte de chaque mob au joueur le plus proche.
- Les mobs proches (`< 32` blocs) et protégés *(boss, nommés, apprivoisés, en combat, blessés, dans l'eau, en chute, villageois en échange)* restent à **100 % 20 Hz** ; les mobs distants inactifs passent de façon étalée à **10 Hz** (`32–64` blocs) puis **5 Hz** (`> 64` blocs).

### 5. Fusion spatiale $O(N)$ des Items & Orbes d'XP (`item_merge.rs` + `ItemEntityMixin` / `ExperienceOrbMixin`)
- Remplace les recherches AABB $O(N^2)$ de `ItemEntity#mergeWithNeighbours()` et `ExperienceOrb#scanForEntities()` par notre grille spatiale 3D plate Rust $O(N)$ dès qu'il y a `≥ 16` drops ou orbes dans la dimension.
- Appelle directement les méthodes vanilla `tryToMerge()` et `merge()` sur le thread principal → **zéro risque de duplication d'items ou corruption NBT**.

### 6. Accélérateur optionnel — Nuclear Radiation (`nuclear_radiation`)
*Activé automatiquement uniquement si `nuclear_radiation` est présent dans le modpack (zéro dépendance obligatoire).*
- Déduplique `InventoryRadCache#rescan()` pour éliminer les $O(N^2)$ re-hashs d'inventaire dans le même tick.
- Scan $O(N)$ 1× par tick des entités réellement radioactives (`bqXRay > 0 || bqNeutron > 0`) : court-circuit immédiat à `0` quand aucune source active n'existe, et noyau Rust (`radiation.rs`) pour les paires exposées $1 / (r^2 + 1)$ dès qu'il y a des sources.
- Cache des seuils minimaux des `MutationRecipe` pour court-circuiter en $O(1)$ les entités non irradiées.

### 7. Accélérateur optionnel — Applied Energistics 2 (`ae2`)
*Activé automatiquement uniquement si `ae2` est présent dans le modpack (ne touche jamais à `insert`/`extract` → zéro risque de dupe/perte d'items).*
- **Mode clés surveillées $O(W)$ :** tant qu'aucun `allStacksWatcher` global n'est actif, ne compare que les clés dans `interests.keySet()` au lieu de re-hasher et reconstruire tout le réseau ME chaque tick.
- **Mode diff complet Rust SIMD + Rayon (`ae2_storage.rs`) :** compare `prev[i]` et `curr[i]` en mémoire off-heap 64-byte aligned par blocs 8-wide XOR, met à jour `prev` et pré-efface `curr` dans la même ligne de cache L1, et ne notifie que les clés réellement modifiées.

---

## Utilisation en jeu

### Installation
Glisse `rustopt-1.0.0.jar` (version universelle multi-OS) dans le dossier `mods/` de ton instance NeoForge **1.21.1** (Client ou Serveur Dédié). Aucune option JVM n'est nécessaire.

### Commandes
- `/rustopt hud` *(Client, aucun droit OP requis)* — Active ou masque un **HUD live compact** affichant en temps réel tes **FPS / frame-time (ms)**, ton **temps de tick serveur (MSPT / TPS)** en solo, et le temps Rust + nb d'objets cullés (se masque automatiquement avec F1/F3).
- `/rustopt hud <top_left|top_right|bottom_left|bottom_right>` — Déplace le HUD dans le coin de ton choix (pratique si tu as une minimap).
- `/rustopt stats` — Affiche :
  - Statut natif, plateforme, threads Rayon, temps moyen en `µs` (Snapshot / Rust Compute / Apply).
  - **FPS / frame-time (ms)**, temps du culling Rust en `µs`, et nombre d'entités / ombres / BlockEntities / particules économisés par frame *(affiché sur Client uniquement)*.
  - Sections **Nuclear Radiation** et **AE2** *(affichées uniquement si ces mods sont présents dans le pack)*.
- `/rustopt toggle` *(OP niveau 2)* — Bascule RustOpt en direct pour comparer MSPT (`/tick query`) et FPS **ON vs OFF**.
- `/rustopt reset` *(OP niveau 2)* — Réinitialise tous les compteurs de télémétrie.

### Configuration (`config/rustopt-common.toml`)
| Section | Option | Défaut | Description |
| :--- | :--- | :---: | :--- |
| `[general]` | `enabled` | `true` | Interrupteur principal de RustOpt. |
| `[general]` | `minEntitiesThreshold` | `256` | Seuil minimum d'entités par dimension pour l'offloading physique Rust. |
| `[general]` | `rayonThreads` | `0` | Threads worker Rayon (`0` = auto `cœurs - 1` ; sur Mac Apple Silicon en solo, `4` lisse les pics). |
| `[physics]` | `spatialCellSize` / `pushStrength` / `maxImpulse` | `2.0` / `0.05` / `1.5` | Paramètres de la grille 3D et de la répulsion vanilla. |
| `[physics]` | `enableCrammingDamage` | `true` | Préserve `maxEntityCramming` en mode offloadé. |
| `[compat]` | `enableNuclearRadiationAccel` | `true` | Accélérateur optionnel Nuclear Radiation. |
| `[compat]` | `enableAe2Accel` / `ae2CacheRefreshIntervalTicks` | `true` / `1` | Accélérateur AE2 (`1` = vanilla chaque tick ; `2–5` possible sur méga-bases). |
| `[clientRender]` | `enableClientRenderAccel` | `true` | Interrupteur principal du culling FPS client. |
| `[clientRender]` | `entityMaxDistance` / `shadowMaxDistance` | `96.0` / `16.0` | Distances max de rendu des entités et de leurs ombres au sol. |
| `[clientRender]` | `minAngularSize` / `closeProtectDistance` | `0.008` / `8.0` | Seuil de taille angulaire projetée et rayon de protection proche. |
| `[clientRender]` | `maxEntitiesPerCell` | `20` | Budget max d'entités visibles par cellule 2×2×2 (`0` = désactivé). |
| `[clientRender]` | `blockEntityMaxDistance` | `64.0` | Distance max de rendu des BlockEntities non-offscreen. |
| `[clientRender]` | `particleMaxDistance` / `maxParticlesPerFrame` | `48.0` / `1500` | Distance max et budget max de particules quad par frame. |
| `[clientRender]` | `hudEnabledByDefault` / `hudPosition` | `false` / `TOP_LEFT` | Active le HUD live dès le lancement et choisit son coin par défaut. |
| `[chunkLoading]` | `enableChunkPrioritizer` / `soloMaxChunksPerTick` | `true` / `16` | Tri directionnel Rust des chunks envoyés et plafond anti-freeze en solo (`0` = rafale vanilla). |
| `[chunkLoading]` | `directionalLookBias` / `immediateChunkRadius` | `1.5` / `3.0` | Poids de priorité devant le regard et rayon immédiat jamais bridé. |
| `[aiThrottle]` | `enableAiThrottle` / `nearDistance` / `farDistance` | `true` / `32.0` / `64.0` | Throttling d'IA des mobs distants (`midIntervalTicks = 2`, `farIntervalTicks = 4`). |
| `[itemMerge]` | `enableItemXpMerge` / `minEntityCount` | `true` / `16` | Seuil et rayon (`itemMergeRadius = 1.5`, `xpMergeRadius = 1.5`) de fusion spatiale $O(N)$. |

---

## Architecture du dépôt

```text
├── build.gradle                     # NeoForge 1.21.1 (ModDevGradle) + cargoBuild / copyNativeLib / cargoTest
├── gradle.properties                # Versions MC 1.21.1 / NeoForge 21.1.268 / métadonnées du mod
├── .github/workflows/build.yml      # CI multi-OS (6 plateformes) → JAR universel + Releases sur tag v*
├── scripts/build-all-natives.sh     # Script local de cross-compilation via cargo-zigbuild
├── rust-core/                       # Bibliothèque native Rust (cdylib + 13 tests unitaires)
│   ├── Cargo.toml                   # jni 0.21, rayon 1.10, LTO fat, panic = "unwind"
│   └── src/
│       ├── lib.rs                   # Points d'entrée JNI + catch_unwind + validation des pointeurs
│       ├── spatial_grid.rs          # Grille spatiale 3D plate O(N) zéro-allocation
│       ├── physics.rs               # Noyau Rayon/SIMD collisions & répulsion entité-entité
│       ├── render_cull.rs           # Noyau Rayon/SIMD frustum, taille angulaire, ombres & densité de foule
│       ├── chunk_priority.rs        # Noyau Rayon/SIMD tri directionnel des chunks à envoyer
│       ├── ai_throttle.rs           # Noyau Rayon/SIMD throttling d'IA par distance joueur
│       ├── item_merge.rs            # Noyau O(N) détection de paires fusionnables Items & Orbes XP
│       ├── radiation.rs             # Noyau Rayon/SIMD proximité radioactive (compat Nuclear Radiation)
│       └── ae2_storage.rs           # Noyau Rayon/SIMD diff de quantités ME (compat AE2)
├── src/compatStubs/java/            # Stubs compileOnly (jamais embarqués dans le JAR) pour NR & AE2
└── src/main/
    ├── java/com/rustopt/
    │   ├── RustOptMod.java          # @Mod : chargement natif au démarrage, config, événements
    │   ├── RustOptConfig.java       # Spécification ModConfigSpec
    │   ├── command/RustOptCommand.java
    │   ├── nativebridge/            # NativeLoader (SHA-256), AlignedNativeBuffer (64 B), NativeBridge (JNI)
    │   ├── sim/EntityBatchOffloader.java
    │   ├── client/                  # ClientRenderCompat (server-safe) + ClientRenderOffloader (FPS)
    │   ├── compat/nr/               # Accélérateur optionnel Nuclear Radiation
    │   ├── compat/ae2/              # Accélérateur optionnel Applied Energistics 2
    │   └── mixin/                   # RustOptMixinPlugin + Mixins serveur, client & compat
    ├── resources/
    │   ├── rustopt.mixins.json
    │   └── natives/<os>-<arch>/     # Binaires natifs embarqués (.dylib, .so, .dll)
    └── templates/META-INF/neoforge.mods.toml
```

---

## Compiler soi-même & JAR universel

### Build local (machine actuelle)
Prérequis : **Java 21 LTS** + **Rust (`cargo`)**.
```bash
./gradlew build
```
Exécute automatiquement `cargo build --release`, les **13 tests unitaires Rust**, les **9 tests d'intégration Java 21 ↔ JNI ↔ Rust**, et génère `build/libs/rustopt-1.0.0.jar`.

### Générer le JAR universel (6 plateformes : Windows, Linux, macOS × x86_64 & ARM64)
- **Via GitHub Actions (recommandé) :** pousse sur `main` (artifact **`rustopt-universal-jar`** dans l'onglet **Actions**) ou crée un tag `git tag v1.1.0 && git push origin v1.1.0` pour publier une Release GitHub automatique contenant les 6 binaires natifs.
- **En local depuis macOS (5 plateformes) :**
  ```bash
  brew install zig
  cargo install cargo-zigbuild
  ./scripts/build-all-natives.sh
  ```
