// Copyright 2026 Google LLC
//
// Licensed under the Apache License, Version 2.0 (the "License");
// you may not use this file except in compliance with the License.
// You may obtain a copy of the License at
//
//      https://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing, software
// distributed under the License is distributed on an "AS IS" BASIS,
// WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
// See the License for the specific language governing permissions and
// limitations under the License.

package dev.cel.extensions;

import static com.google.common.base.Preconditions.checkNotNull;

import com.google.common.collect.ImmutableSet;
import com.google.errorprone.annotations.Immutable;
import dev.cel.common.exceptions.CelBadFormatException;
import dev.cel.runtime.CelFunctionBinding;
import dev.cel.runtime.CelLiteRuntimeBuilder;
import dev.cel.runtime.CelLiteRuntimeLibrary;
import java.util.Set;

/** Runtime implementation of CEL Network extension functions. */
@Immutable
public final class CelNetworkRuntimeLibrary implements CelLiteRuntimeLibrary {

  /** Enumeration of runtime function bindings for the Network extension. */
  public enum Function {
    CIDR(
        "cidr",
        ImmutableSet.of(
            CelFunctionBinding.from(
                "string_to_cidr", String.class, CelNetworkRuntimeLibrary::parseCidr))),
    CONTAINS_CIDR(
        "containsCIDR",
        ImmutableSet.of(
            CelFunctionBinding.from(
                "cidr_contains_cidr", CelCidr.class, CelCidr.class, CelCidr::containsCidr),
            CelFunctionBinding.from(
                "cidr_contains_cidr_string",
                CelCidr.class,
                String.class,
                (parent, childStr) -> parent.containsCidr(parseCidr(childStr))))),
    CONTAINS_IP(
        "containsIP",
        ImmutableSet.of(
            CelFunctionBinding.from(
                "cidr_contains_ip_ip", CelCidr.class, CelIpAddress.class, CelCidr::containsIp),
            CelFunctionBinding.from(
                "cidr_contains_ip_string",
                CelCidr.class,
                String.class,
                (cidr, ipStr) -> cidr.containsIp(parseIp(ipStr))))),
    FAMILY(
        "family",
        ImmutableSet.of(
            CelFunctionBinding.from(
                "ip_family", CelIpAddress.class, CelNetworkRuntimeLibrary::family))),
    IP(
        "ip",
        ImmutableSet.of(
            CelFunctionBinding.from(
                "string_to_ip", String.class, CelNetworkRuntimeLibrary::parseIp),
            CelFunctionBinding.from("cidr_ip", CelCidr.class, CelCidr::ip))),
    IP_IS_CANONICAL(
        "ip.isCanonical",
        ImmutableSet.of(
            CelFunctionBinding.from(
                "ip_is_canonical", String.class, CelNetworkRuntimeLibrary::isCanonical))),
    IS_CIDR(
        "isCIDR",
        ImmutableSet.of(CelFunctionBinding.from("is_cidr", String.class, CelCidr::isValid))),
    IS_GLOBAL_UNICAST(
        "isGlobalUnicast",
        ImmutableSet.of(
            CelFunctionBinding.from(
                "ip_is_global_unicast", CelIpAddress.class, CelIpAddress::isGlobalUnicast))),
    IS_IP(
        "isIP",
        ImmutableSet.of(CelFunctionBinding.from("is_ip", String.class, CelIpAddress::isValid))),
    IS_LINK_LOCAL_MULTICAST(
        "isLinkLocalMulticast",
        ImmutableSet.of(
            CelFunctionBinding.from(
                "ip_is_link_local_multicast",
                CelIpAddress.class,
                CelIpAddress::isLinkLocalMulticast))),
    IS_LINK_LOCAL_UNICAST(
        "isLinkLocalUnicast",
        ImmutableSet.of(
            CelFunctionBinding.from(
                "ip_is_link_local_unicast", CelIpAddress.class, CelIpAddress::isLinkLocalUnicast))),
    IS_LOOPBACK(
        "isLoopback",
        ImmutableSet.of(
            CelFunctionBinding.from(
                "ip_is_loopback", CelIpAddress.class, CelIpAddress::isLoopback))),
    IS_MASK(
        "isMask",
        ImmutableSet.of(CelFunctionBinding.from("cidr_is_mask", CelCidr.class, CelCidr::isMask))),
    IS_UNSPECIFIED(
        "isUnspecified",
        ImmutableSet.of(
            CelFunctionBinding.from(
                "ip_is_unspecified", CelIpAddress.class, CelIpAddress::isUnspecified))),
    MASKED(
        "masked",
        ImmutableSet.of(CelFunctionBinding.from("cidr_masked", CelCidr.class, CelCidr::masked))),
    PREFIX_LENGTH(
        "prefixLength",
        ImmutableSet.of(
            CelFunctionBinding.from(
                "cidr_prefix_length", CelCidr.class, cidr -> (long) cidr.prefixLength()))),
    STRING(
        "string",
        ImmutableSet.of(
            CelFunctionBinding.from(
                "ip_to_string", CelIpAddress.class, CelIpAddress::toCanonicalString),
            CelFunctionBinding.from("cidr_to_string", CelCidr.class, CelCidr::toCanonicalString)));

    private final String functionName;
    private final ImmutableSet<CelFunctionBinding> functionBindings;

    Function(String functionName, ImmutableSet<CelFunctionBinding> functionBindings) {
      this.functionName = functionName;
      this.functionBindings = functionBindings;
    }
  }

  private static final CelNetworkRuntimeLibrary VERSION_1 =
      new CelNetworkRuntimeLibrary(ImmutableSet.copyOf(Function.values()));

  /** Returns the latest version of the 'network' runtime functions. */
  public static CelNetworkRuntimeLibrary network() {
    return VERSION_1;
  }

  /**
   * Returns the specified version of the 'network' runtime functions.
   *
   * <p>Supported versions are {@code 0}, {@code 1}, and {@link Integer#MAX_VALUE}.
   *
   * @throws IllegalArgumentException if {@code version} is not supported.
   */
  public static CelNetworkRuntimeLibrary network(int version) {
    // Versions 0 and 1 expose the same full function set for default-v0 YAML environments and v1
    // parity.
    switch (version) {
      case 0:
      case 1:
      case Integer.MAX_VALUE:
        return VERSION_1;
      default:
        throw new IllegalArgumentException("Unsupported 'network' extension version " + version);
    }
  }

  /** Returns the 'network' runtime functions with only the specified functions. */
  public static CelNetworkRuntimeLibrary network(Function... functions) {
    return network(ImmutableSet.copyOf(checkNotNull(functions)));
  }

  /** Returns the 'network' runtime functions with only the specified functions. */
  public static CelNetworkRuntimeLibrary network(Set<Function> functions) {
    return new CelNetworkRuntimeLibrary(checkNotNull(functions));
  }

  private final ImmutableSet<Function> functions;

  CelNetworkRuntimeLibrary(Set<Function> functions) {
    this.functions = ImmutableSet.copyOf(checkNotNull(functions));
  }

  @Override
  public void setRuntimeOptions(CelLiteRuntimeBuilder runtimeBuilder) {
    CelLiteRuntimeBuilder checkedBuilder = checkNotNull(runtimeBuilder);
    checkedBuilder.addTypeProvider(CelNetworkTypeProvider.INSTANCE);
    checkedBuilder.addFunctionBindings(newFunctionBindings());
  }

  /** Creates the {@link CelFunctionBinding}s for the configured network functions. */
  public ImmutableSet<CelFunctionBinding> newFunctionBindings() {
    ImmutableSet.Builder<CelFunctionBinding> builder = ImmutableSet.builder();
    for (Function function : functions) {
      builder.addAll(
          CelFunctionBinding.fromOverloads(function.functionName, function.functionBindings));
    }
    return builder.build();
  }

  private static long family(CelIpAddress ip) {
    return ip.family() == CelIpAddress.Family.IPV4 ? 4L : 6L;
  }

  private static CelIpAddress parseIp(String raw) {
    return CelIpAddress.parse(raw, CelBadFormatException::new);
  }

  private static CelCidr parseCidr(String raw) {
    return CelCidr.parse(raw, CelBadFormatException::new);
  }

  private static boolean isCanonical(String raw) {
    return parseIp(raw).toCanonicalString().equals(raw);
  }
}
