package org.sensepitch.edge;

import lombok.Builder;

/// One group of the request headers the edge sends to the upstream, see [UpstreamHeadersConfig].
///
/// @param disabled the headers of the group are not sent to the upstream; the edge still looks
///   the values up, uses them and logs them. A flag, so a later configuration layer can switch
///   off a default.
@Builder(toBuilder = true)
public record UpstreamHeaderGroupConfig(boolean disabled) {}
