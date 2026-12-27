/**
 * The emulator's lifecycle pieces every Floci emulator shares: the init-hook phases and the directories their scripts
 * are read from ({@link io.floci.core.lifecycle.InitializationHook}), the runner that executes them
 * ({@link io.floci.core.lifecycle.InitializationHooksRunner}), what ran in each phase
 * ({@link io.floci.core.lifecycle.InitLifecycleState}), and the hook services implement to clear their state on a
 * reset ({@link io.floci.core.lifecycle.Resettable}).
 */
package io.floci.core.lifecycle;
