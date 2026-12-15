# RustOpt — Accélération Native Rust (SIMD + Multithreading) pour Minecraft 1.21.1 (NeoForge)

**RustOpt** est un mod d'optimisation serveur/solo pour **Minecraft 1.21.1 (NeoForge)** qui déporte certains calculs lourds de simulation vers une bibliothèque native compilée en **Rust** (`cdylib`), exploitant le vrai multithreading (**Rayon**) et la vectorisation **SIMD** — **sans aucun argument JVM requis** côté joueur (Java 21 LTS standard, compatible Client et Serveur Dédié).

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

Minecraft (`ServerLevel`, `Entity`, chunks…) n'est **pas thread-safe** : un thread externe ne doit jamais modifier directement des objets Java du jeu. RustOpt applique donc strictement un pipeline en **3 phases** à chaque tick serveur :

```text
  [Thread Principal Java]             [Pool de Threads Rust (Rayon + SIMD)]             [Thread Principal Java]
  ┌─────────────────────┐             ┌───────────────────────────────────┐             ┌─────────────────────┐
  │    1. SNAPSHOT      │  Pointeurs  │            2. COMPUTE             │  Résultats  │   3. APPLY DELTAS   │
  │  Écriture des états │ ──────────► │  Grille spatiale 3D plate O(N) +  │ ──────────► │  Application propre │
  │  en RAM off-heap    │  alignés    │  calcul parallèle sur N cœurs CPU │  off-heap   │  via Entity#push(), │
  │  (DirectByteBuffer) │  64 octets  │  sans toucher à aucun objet Java  │  zéro-copie │  watchers AE2, etc. │
  └─────────────────────┘             └───────────────────────────────────┘             └─────────────────────┘
```

### Pourquoi c'est rapide, sûr et « zéro-config » ?
- **Java 21 LTS pur (JNI + `ByteBuffer.allocateDirect`) :** n'utilise ni `java.lang.foreign` (qui demanderait `--enable-preview`), ni `LWJGL MemoryUtil` (absent des serveurs dédiés NeoForge).
- **Mémoire *off-heap* alignée sur 64 octets en Structure of Arrays (SoA) :** les coordonnées `pos_x`, `pos_y`, `pos_z`, vitesses, rayons et résultats sont stockés dans des tableaux contigus séparés, invisibles pour le Garbage Collector Java et alignés sur les lignes de cache CPU / vecteurs AVX-512 & NEON. L'adresse brute n'est extraite via JNI qu'**une seule fois** à l'allocation ou lors d'un agrandissement.
- **Sûreté FFI & Stabilité JVM :** chaque point d'entrée Rust (`#[unsafe(no_mangle)] pub extern "system"`) est protégé par `std::panic::catch_unwind` (un `panic!` Rust ne peut jamais tuer la JVM) et valide tous les pointeurs avant tout accès mémoire.
- **Fallback gracieux automatique :** au démarrage (`@Mod`), `NativeLoader` détecte l'OS/architecture, extrait le binaire embarqué avec vérification de hash **SHA-256** (pour ne pas réécrire le fichier à chaque lancement), puis appelle `System.load()`. Si l'OS n'est pas supporté, RustOpt logge un avertissement et laisse Minecraft tourner en vanilla sans crasher.

---

## Les 3 accélérateurs inclus

### 1. Collisions & répulsion d'entités (Vanilla + tous les mods)
En vanilla, chaque `LivingEntity` appelle `pushEntities()` et cherche tous ses voisins : dans un enclos ou une ferme à mobs, le coût explose en **$O(N^2)$**.
- **Ce que fait RustOpt :** dès que le nombre d'entités éligibles atteint `minEntitiesThreshold` (défaut : `256`), `ServerLevelMixin` lance le pipeline Rust (grille de hachage spatial 3D plate construite **sans allocation heap par tick** + répulsion exacte `Entity#push` en parallèle via Rayon), puis `LivingEntityMixin` court-circuite `pushEntities()` en $O(1)$ uniquement pour les entités traitées.
- **Compatibilité modpacks :**
  - Préserve la mécanique vanilla `maxEntityCramming`.
  - Détecte automatiquement (via `ClassValue`, coût ~1 ns) les entités moddées qui redéfinissent `doPush(Entity)` ainsi que les règles de collision d'équipes / véhicules, et les laisse en vanilla pour ne casser aucun comportement de mod.

### 2. Accélérateur optionnel — Nuclear Radiation (`nuclear_radiation`)
*Activé automatiquement uniquement si le mod `nuclear_radiation` est installé (aucune dépendance obligatoire).*
- **Problème résolu :** `EntityDoseProcessor#computeNearbyEntities()` appelait `InventoryRadCache#rescan()` sur chaque voisin de chaque entité, provoquant $O(N^2)$ re-hashs d'inventaire (avec allocations `Stream` / `ArrayList`) à chaque tick même quand aucune entité n'était radioactive.
- **Ce que fait RustOpt :**
  - Déduplique `InventoryRadCache#rescan()` pour qu'une entité ne soit jamais re-scannée deux fois dans le même tick.
  - Effectue un seul passage $O(N)$ par tick pour lister les seules entités réellement radioactives (`bqXRay > 0 || bqNeutron > 0`) — s'il y en a `0`, le calcul de proximité renvoie instantanément `0`.
  - S'il y a des sources radioactives actives, le noyau Rust (`radiation.rs`) calcule en parallèle toutes les paires `(receveur, source)` dans le rayon et le facteur exact `1 / (dist² + 1)`, puis Java applique `ShieldingRaycast.cast` uniquement sur les paires exposées.
  - Met en cache les seuils minimaux des `MutationRecipe` chargées pour éviter de parcourir les recettes sur les entités non irradiées.

### 3. Accélérateur optionnel — Applied Energistics 2 (`ae2`)
*Activé automatiquement uniquement si `ae2` est installé (zéro touche à `insert`/`extract` → zéro risque de duplication ou perte d'items).*
- **Problème résolu :** dès qu'un réseau ME possède un watcher (Level Emitter, Storage Monitor, Crafting Card, Terminal), `StorageService#updateCachedStacks()` effectuait chaque tick 3 parcours complets de HashMap (`clear()` + ré-insertion de tous les types d'items du réseau).
- **Ce que fait RustOpt :**
  - **Mode clés surveillées $O(W)$ :** tant qu'aucun watcher global (`allStacksWatchers`) n'est ouvert, ne compare que les clés réellement surveillées (`interests.keySet()`).
  - **Mode diff complet Rust SIMD + Rayon (`ae2_storage.rs`) :** lorsqu'un watcher global est actif, compare `prev[i]` et `curr[i]` en mémoire off-heap 64-byte aligned par blocs 8-wide XOR, met à jour `prev` et pré-efface `curr` dans la même passe cache L1, et ne notifie Java que pour les clés réellement modifiées.

---

## Utilisation en jeu

### Installation
Glisse simplement `rustopt-1.0.0.jar` dans le dossier `mods/` de ton instance NeoForge **1.21.1** (Client ou Serveur Dédié). Aucune option JVM n'est nécessaire.

### Commandes
- `/rustopt stats` — Affiche le statut du moteur natif, la plateforme, le nombre de threads Rayon, les temps moyens en microsecondes (`µs`) (Snapshot / Rust Compute / Apply), et les sections **Nuclear Radiation** / **AE2** *uniquement si ces mods sont présents dans le pack*.
- `/rustopt toggle` *(OP niveau 2)* — Active ou désactive RustOpt en direct pour faire des comparaisons A/B avec `/tick query` ou Spark.
- `/rustopt reset` *(OP niveau 2)* — Réinitialise les compteurs de télémétrie.

### Configuration (`config/rustopt-common.toml`)
| Option | Défaut | Description |
| :--- | :---: | :--- |
| `enabled` | `true` | Active ou désactive RustOpt globalement. |
| `minEntitiesThreshold` | `256` | Nombre minimum d'entités éligibles dans une dimension pour activer l'offloading Rust. |
| `rayonThreads` | `0` | Nombre de worker threads Rayon (`0` = auto `cœurs - 1`). Sur Mac Apple Silicon en solo, `4` peut lisser les pics. |
| `spatialCellSize` | `2.0` | Taille minimale des cellules de la grille 3D (s'adapte automatiquement aux grands mobs jusqu'à `6.0`). |
| `pushStrength` | `0.05` | Force de répulsion vanilla de base. |
| `velocityDamping` | `0.0` | Amortissement SIMD optionnel sur les mobs non-joueurs (`0.0` = désactivé). |
| `maxImpulse` | `1.5` | Plafond d'impulsion horizontale par tick (évite le tunneling dans les fosses à mobs). |
| `enableCrammingDamage` | `true` | Conserve les dégâts vanilla de `maxEntityCramming`. |
| `enableNuclearRadiationAccel` | `true` | Active l'accélérateur optionnel Nuclear Radiation (si présent). |
| `enableAe2Accel` | `true` | Active l'accélérateur optionnel AE2 (si présent). |
| `ae2CacheRefreshIntervalTicks` | `1` | Intervalle de rafraîchissement du cache AE2 (`1` = vanilla chaque tick ; `2–5` possible sur méga-bases). |

---

## Architecture du dépôt

```text
├── build.gradle                     # NeoForge 1.21.1 (ModDevGradle) + tâches cargoBuild / copyNativeLib / cargoTest
├── gradle.properties                # Versions MC 1.21.1 / NeoForge 21.1.268 / métadonnées du mod
├── .github/workflows/build.yml      # CI multi-OS (6 plateformes) → génère le JAR universel
├── scripts/build-all-natives.sh     # Script local de cross-compilation via cargo-zigbuild
├── rust-core/                       # Bibliothèque native Rust (cdylib + tests unitaires)
│   ├── Cargo.toml                   # jni 0.21, rayon 1.10, LTO fat, panic = "unwind"
│   └── src/
│       ├── lib.rs                   # Points d'entrée JNI + catch_unwind + validation des pointeurs
│       ├── spatial_grid.rs          # Grille spatiale 3D plate O(N) zéro-allocation par tick
│       ├── physics.rs               # Noyau Rayon/SIMD collisions & répulsion entité-entité
│       ├── radiation.rs             # Noyau Rayon/SIMD proximité radioactive (compat Nuclear Radiation)
│       └── ae2_storage.rs           # Noyau Rayon/SIMD diff de quantités ME (compat AE2)
├── src/compatStubs/java/            # Stubs compileOnly (jamais inclus dans le JAR final) pour NR & AE2
└── src/main/
    ├── java/com/rustopt/
    │   ├── RustOptMod.java          # @Mod : chargement natif au démarrage, config, événements
    │   ├── RustOptConfig.java       # Spécification ModConfigSpec
    │   ├── command/RustOptCommand.java
    │   ├── nativebridge/            # NativeLoader (SHA-256), AlignedNativeBuffer (64 B), NativeBridge (JNI)
    │   ├── sim/EntityBatchOffloader.java
    │   ├── compat/nr/               # Accélérateur optionnel Nuclear Radiation
    │   ├── compat/ae2/              # Accélérateur optionnel Applied Energistics 2
    │   └── mixin/                   # RustOptMixinPlugin (IMixinConfigPlugin) + Mixins core & compat
    ├── resources/
    │   ├── rustopt.mixins.json
    │   └── natives/<os>-<arch>/     # Binaires natifs embarqués (.dylib, .so, .dll)
    └── templates/META-INF/neoforge.mods.toml
```

---

## Compiler soi-même & JAR universel

### Build local (pour ta machine actuelle)
Prérequis : **Java 21 LTS** + **Rust (`cargo`)**.
```bash
./gradlew build
```
Cette commande exécute automatiquement :
1. `cargo build --release` (compile la bibliothèque native pour ton OS/arch et la copie dans `src/main/resources/natives/<os>-<arch>/`),
2. `cargo test` (8 tests unitaires Rust),
3. `./gradlew test` (5 tests d'intégration Java 21 ↔ JNI ↔ Rust réels),
4. la génération du JAR dans `build/libs/rustopt-1.0.0.jar`.

### Générer un JAR universel (Windows + Linux + macOS, x86_64 & ARM64)
- **Via GitHub Actions (recommandé, 6 plateformes) :** pousse le projet sur GitHub — le workflow `.github/workflows/build.yml` compile les 6 binaires natifs sur leurs runners respectifs, les rassemble dans `src/main/resources/natives/`, lance `./gradlew build -PskipCargoBuild=true` et publie l'artifact `rustopt-universal-jar` (ou une Release automatique sur un tag `v*`).
- **En local depuis macOS (5 plateformes) :**
  ```bash
  brew install zig
  cargo install cargo-zigbuild
  ./scripts/build-all-natives.sh
  ```
