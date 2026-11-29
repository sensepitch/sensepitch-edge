package org.sensepitch.edge;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/// The [IpTraits] record and its builder defaults. How the traits reach a request is in
/// [IpTraitsHandlerTest].
class IpTraitsTest {

  @Test
  void emptyKnowsNothing() {
    assertThat(IpTraits.EMPTY.isAsnKnown()).isFalse();
    assertThat(IpTraits.EMPTY.isoCountry()).isNull();
    assertThat(IpTraits.EMPTY.crawler()).isNull();
    assertThat(IpTraits.builder().asn(0).build().isAsnKnown()).isTrue();
  }
}
