package io.lisops.foundation.health;

import java.util.concurrent.Callable;

public record DependencyProbe(String name, Callable<Boolean> available) {}
