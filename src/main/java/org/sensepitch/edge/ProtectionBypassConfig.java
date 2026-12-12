package org.sensepitch.edge;

import java.util.List;
import lombok.Builder;

/// The `bypass` block of the protection, see [ProtectionBypass].
///
/// @param uris URIs let through, a trailing `*` matches a prefix
/// @param remotes client addresses let through
/// @param uriRegexps regular expressions, a request is let through if one matches the whole
///   path, the request target before `?`, not decoded; see [UriBypassMatch]
/// @author Jens Wilke
@Builder(toBuilder = true)
public record ProtectionBypassConfig(
    List<String> uris, List<String> remotes, List<String> uriRegexps) {}
