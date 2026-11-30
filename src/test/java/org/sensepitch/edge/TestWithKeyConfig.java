package org.sensepitch.edge;

import lombok.Builder;

/// @author Jens Wilke
@Builder(toBuilder = true)
public record TestWithKeyConfig(String key, int number) implements HasKey {

  /// A key the record refuses, like a component validating the key it gets from its map entry
  public static final String REFUSED_KEY = "refused";

  public TestWithKeyConfig {
    if (REFUSED_KEY.equals(key)) {
      throw new IllegalArgumentException("key " + key + " is not allowed");
    }
  }
}
