/**
 * Shared Jackson 2 compatibility policy and the setup of the emulators' request and response mappers: Jackson 3 with Jackson 2's defaults, because each
 * emulator reproduces wire contracts written and tested against Jackson 2, with Jackson 2's nesting limit. Strings keep
 * Jackson 3's 100 MB limit, not Jackson 2's 20 MB; an emulator that takes larger bodies raises it for its
 * large-payload mappers with {@code jackson.max-string-length}.
 *
 * <p>Not the storage mappers: the files the storage backends write are read by {@link io.floci.core.storage.StorageJson}
 * with no string limit at all.
 */
package io.floci.core.json;
