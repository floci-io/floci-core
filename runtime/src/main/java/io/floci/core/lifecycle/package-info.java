/**
 * The emulator's lifecycle pieces every Floci emulator shares: the init-hook phases and the directories their scripts
 * are read from ({@link io.floci.core.lifecycle.InitializationHook}), the runner that executes them
 * ({@link io.floci.core.lifecycle.InitializationHooksRunner}), what ran in each phase
 * ({@link io.floci.core.lifecycle.InitLifecycleState}), the hook services implement to clear their state on a
 * reset ({@link io.floci.core.lifecycle.Resettable}), and the ordered hooks they implement to take part in the
 * startup and shutdown ({@link io.floci.core.lifecycle.StartupHook}, {@link io.floci.core.lifecycle.HttpStartedHook},
 * {@link io.floci.core.lifecycle.ShutdownHook}) and the banner
 * ({@link io.floci.core.lifecycle.BannerContributor}). {@link io.floci.core.lifecycle.LifecycleSequence} runs them all
 * in order, with the steps every emulator has.
 */
package io.floci.core.lifecycle;
