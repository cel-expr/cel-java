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

import com.google.auto.value.AutoValue;
import com.google.errorprone.annotations.CheckReturnValue;
import com.google.errorprone.annotations.Immutable;
import dev.cel.common.types.OpaqueType;
import dev.cel.common.values.OpaqueValue;
import dev.cel.extensions.CelIpAddress.ParseError;
import dev.cel.extensions.CelIpAddress.ParseErrorKind;
import java.util.function.Function;
import org.jspecify.annotations.Nullable;

/** Immutable CEL opaque value representing an IPv4 or IPv6 CIDR prefix ({@code net.CIDR}). */
@AutoValue
@Immutable
@CheckReturnValue
public abstract class CelCidr extends OpaqueValue {

  /** CEL opaque type for {@code net.CIDR}. */
  public static final OpaqueType CIDR_TYPE = OpaqueType.create("net.CIDR");

  // Maximum valid CIDR length: 45-char IPv6 with embedded IPv4 plus "/128".
  private static final int MAX_CIDR_LENGTH = CelIpAddress.MAX_IP_LENGTH + 4;
  private static final int INVALID_PREFIX = -1;

  /**
   * Parses an ASCII IPv4 or IPv6 CIDR prefix string in {@code "<address>/<prefixLength>"} notation,
   * preserving any unmasked host bits in the address.
   *
   * <p>Leading zeros in IPv4 octets or prefix lengths, IPv6 zone identifiers ({@code %zone}), and
   * IPv4-mapped IPv6 addresses ({@code ::ffff:x.x.x.x/n}) are rejected.
   *
   * @throws IllegalArgumentException if {@code raw} lacks {@code '/'}, has an invalid IP literal or
   *     prefix length outside {@code [0, 32]} (IPv4) or {@code [0, 128]} (IPv6), contains a zone
   *     identifier, or uses an IPv4-mapped IPv6 address
   */
  public static CelCidr parse(String raw) {
    return parse(raw, IllegalArgumentException::new);
  }

  private static <E extends RuntimeException> CelCidr parse(
      String raw, Function<String, E> exceptionFactory) {
    String checkedRaw = checkNotNull(raw);
    ParseError error = new ParseError();
    CelCidr cidr = parseInternal(checkedRaw, error);
    if (cidr == null) {
      throw exceptionFactory.apply(formatError(checkedRaw, error));
    }
    return cidr;
  }

  /** Returns {@code true} if {@code raw} is a valid IPv4 or IPv6 CIDR literal. */
  static boolean isValid(String raw) {
    return parseInternal(checkNotNull(raw), /* error= */ null) != null;
  }

  @Override
  public CelCidr value() {
    return this;
  }

  @Override
  public OpaqueType celType() {
    return CIDR_TYPE;
  }

  @Override
  public final String toString() {
    return toCanonicalString();
  }

  /** Returns the underlying {@link CelIpAddress}, preserving any unmasked host bits. */
  abstract CelIpAddress ip();

  /** Returns the CIDR prefix length in bits. */
  abstract int prefixLength();

  /** Returns a new {@link CelCidr} with host bits beyond {@link #prefixLength()} zeroed out. */
  CelCidr masked() {
    return create(ip().mask(prefixLength()), prefixLength());
  }

  /** Returns {@code true} if all host bits beyond {@link #prefixLength()} are zero. */
  boolean isMask() {
    return ip().equals(ip().mask(prefixLength()));
  }

  /**
   * Returns {@code true} if {@code otherIp} belongs to this CIDR's network prefix, masking out any
   * host bits in this CIDR's address before comparison.
   */
  boolean containsIp(CelIpAddress otherIp) {
    return ip().matchesPrefix(checkNotNull(otherIp), prefixLength());
  }

  /**
   * Returns {@code true} if this CIDR's network prefix contains all addresses in {@code other}'s
   * network prefix, masking out any host bits in both CIDRs before comparison.
   */
  boolean containsCidr(CelCidr other) {
    CelCidr checkedOther = checkNotNull(other);
    return this.prefixLength() <= checkedOther.prefixLength() && this.containsIp(checkedOther.ip());
  }

  /** Returns the canonical string form {@code "<canonical-ip>/<prefixLength>"}. */
  String toCanonicalString() {
    return ip().toCanonicalString() + "/" + prefixLength();
  }

  private static CelCidr create(CelIpAddress ip, int prefixLength) {
    return new AutoValue_CelCidr(ip, prefixLength);
  }

  private static @Nullable CelCidr parseInternal(String raw, @Nullable ParseError error) {
    if (raw.length() > MAX_CIDR_LENGTH) {
      CelIpAddress.recordSyntaxError(error, "CIDR too long");
      return null;
    }
    int slash = raw.lastIndexOf('/');
    if (slash < 0) {
      CelIpAddress.recordSyntaxError(error, "no '/'");
      return null;
    }
    CelIpAddress ip = CelIpAddress.parseRange(raw, slash, error);
    if (ip == null) {
      return null;
    }
    int prefixLength = parsePrefixLength(raw, slash + 1, ip.family().bitLength(), error);
    if (prefixLength == INVALID_PREFIX) {
      return null;
    }
    return create(ip, prefixLength);
  }

  private static int parsePrefixLength(
      String raw, int start, int maxBits, @Nullable ParseError error) {
    int len = raw.length();
    if (start == len) {
      CelIpAddress.recordSyntaxError(error, "empty prefix");
      return INVALID_PREFIX;
    }
    if (len - start > 1 && raw.charAt(start) == '0') {
      CelIpAddress.recordSyntaxError(error, "prefix length has leading zero");
      return INVALID_PREFIX;
    }
    int value = 0;
    for (int i = start; i < len; i++) {
      char c = raw.charAt(i);
      if (c < '0' || c > '9') {
        CelIpAddress.recordSyntaxError(error, "invalid prefix length");
        return INVALID_PREFIX;
      }
      value = value * 10 + (c - '0');
      if (value > maxBits) {
        CelIpAddress.recordSyntaxError(error, "prefix length out of range");
        return INVALID_PREFIX;
      }
    }
    return value;
  }

  private static String formatError(String raw, ParseError error) {
    String display = CelIpAddress.truncateForError(raw, MAX_CIDR_LENGTH);
    if (error.kind == ParseErrorKind.ZONE_NOT_ALLOWED) {
      return "CIDR '" + display + "' with zone value is not allowed";
    }
    if (error.kind == ParseErrorKind.IPV4_MAPPED_NOT_ALLOWED) {
      return "IPv4-mapped IPv6 address '" + display + "' is not allowed";
    }
    return "CIDR '" + display + "' parse error during conversion from string: " + error.detail;
  }

  CelCidr() {}
}
