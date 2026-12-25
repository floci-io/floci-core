# Config key inventory

The canonical floci-core config keys, the key each emulator uses today, and the generator that keeps the table in step with the emulators. The accepted alias inventory is read from the same core and emulator source.

| File | What it is |
|---|---|
| `config-keys.md` | The mapping table: canonical core key against each emulator's key, default and notes. The table part is generated; the prose around it is hand-written. |
| `core-relevant.md` | Generated. Every key of the core groups, per emulator, with env var, type, default, bundled value and source line. |
| `dumps/<emulator>.tsv` | Generated. Every config key of each emulator, so nothing is lost. |
| `dumps/refs.tsv` | Generated. The emulator commits and each declared core source tag/commit. |
| `legacy-keys.md` | Generated accepted aliases, environment spellings and unit conversions. |
| `generate.py` | The generator (Python 3 standard library only). |

## Regenerate

```sh
python3 -I generate.py --fetch   # fetch emulator refs and core tags, then regenerate
python3 -I generate.py           # regenerate from the refs as they are
```

The script reads `origin/main` of `floci-aws`, `floci-az`, `floci-gcp` and `floci-oci` with `git show` and `git grep`, never the working trees, so whatever branch is checked out does not matter. It expects the four repos next to this floci-core checkout (`../floci-aws` and so on), or, in a git worktree, next to the main checkout; use `--root DIR` or `FLOCI_ROOT` for another location, and `--ref REF` for another ref.

Current keys and defaults are discovered from the mappings; edit `NOTES` in `generate.py` only for explanatory contracts. Do not edit the generated files or the part of `config-keys.md` between the `GENERATED` markers.

## Check

```sh
python3 -I generate.py --check            # exit 1 on drift
python3 -I generate.py --check --strict   # also compare source line numbers
```

`--check` needs the four emulator repos, so it runs on a developer machine, not in floci-core's CI. Run it before changing a mapping row and after an emulator adds or renames a key.

`--check` regenerates everything in memory and diffs it against the files on disk. A key added, removed, renamed, retyped or given a new default shows up as a diff. Current core-group keys receive mapping rows automatically; the coverage section reports any unclaimed keys. By default line numbers are ignored, so an unrelated edit to `EmulatorConfig.java` is not drift.

## Sources used

`dumps/refs.tsv` holds the commit of each emulator and the peeled commit of its declared core tag. The tags must exist locally; `--fetch` fetches core tags as well as emulator remote refs. No JAR inspection or locally installed artifact substitutes for the published version's source.

## What the parser handles

It reads each emulator's declared `floci-core.version` from its POM, loads configuration interfaces from the matching `v<version>` Git tag in the sibling floci-core repository, and walks each emulator's root `@ConfigMapping`. Source commits are pinned once per run. Missing source tags and unresolved inherited interfaces fail rather than silently dropping inherited keys. It includes:

- property names in SmallRye's kebab case, `@WithName`, `@WithParentName`;
- nested group interfaces, resolved by lexical scope first and then by simple name, including groups declared as siblings of the root and inside other groups;
- `Optional<Group>`, `Map<String, Group>` (`.*.`), `List<Group>` (`[*].`), and leaf `Optional`, `OptionalInt`, `List`, `Map`, enums;
- `@WithDefault` string constants (concatenations of literals too), `@Deprecated`, and `@WithDefault` on a group (recorded as a flag);
- interface inheritance (`extends`), covariant groups and redeclared defaults, with one effective method per name;
- the bundled `application.yml` values for each key, and any key under the prefix there that matches no mapping method.

## Known limits

- Alias discovery covers literal `new LegacyKey(...)` declarations in the shared alias source and the service-loaded identity provider. Computed aliases or aliases constructed in another helper require extending the parser.
- It is a lexer and a brace matcher, not a Java compiler. A `@WithDefault` that is not a string literal (a constant reference) is kept as source text in `<...>`; such values are not evaluated by this generator.
- `@WithConverter` (aws's `docker.connect-timeout`) is reported but does not change the key name. Not handled because no repo uses them today: `@WithDefaults`, `@WithUnnamedKey`, `@WithKeys` (flagged if they appear, but names are not adjusted), a naming strategy other than kebab case, and `@ConfigMapping(namingStrategy = ...)`.
- Keys read outside `@ConfigMapping` are not inventoried: `@ConfigProperty` injections (for example aws's `localstack.parity`) and the `resolveProperty("floci....")` calls in each `TlsConfigSource`. Hard-coded values are outside this inventory; the table covers declared mapping keys.
- Values set by other config sources are not reflected in the defaults: aws's `HostDefaultsConfigSource` (native binary outside a container), the `ENV` lines of the images (`STORAGE_PERSISTENT_PATH=/app/data` in all four), and `%profile` sections of `application.yml`, which the YAML reader skips.
- The YAML reader covers the block style the four `application.yml` files use (mappings, scalar and mapping sequences, flow lists, block scalars); anchors, aliases and multi-document files are not supported.
- The env column turns a Map key or list index into `*`. For a Map key containing a dash the real env var is ambiguous, which SmallRye resolves only if the key also appears in another source.

## Parser regressions

```sh
python3 -m unittest discover -s contract/config-keys -p "test_*.py"
```

The parser tests cover inherited core groups, covariant overrides and defaults, alias conversion metadata, and failure on unresolved inheritance. Use `--check --strict` after regenerating against pinned source refs.
