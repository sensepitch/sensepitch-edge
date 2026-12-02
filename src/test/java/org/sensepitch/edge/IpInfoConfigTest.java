package org.sensepitch.edge;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

/// The built values and rejected values of [IpInfoConfig]. The path derived from the token is in
/// `ScratchDirectoryConfigTest`.
///
/// @author Jens Wilke
class IpInfoConfigTest {

  static final String PATH = "/data/ipinfo.mmdb";

  static final SecretConfig TOKEN = SecretConfig.builder().value("token").build();

  @Test
  void builtValues() {
    IpInfoConfig config = IpInfoConfig.builder().path(PATH).token(TOKEN).build();
    assertThat(config.path()).isEqualTo(PATH);
    assertThat(config.token()).isEqualTo(TOKEN);
    assertThat(config.toBuilder().build()).isEqualTo(config);
  }

  @Test
  void pathOrTokenIsRequired() {
    assertThatThrownBy(() -> IpInfoConfig.builder().build())
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage(
            "ipLookup.ipInfo needs a path or a token; to look up no IPinfo database, omit"
                + " ipLookup.ipInfo");
  }
}
