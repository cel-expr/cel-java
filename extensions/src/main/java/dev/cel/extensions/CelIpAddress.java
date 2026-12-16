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
import java.util.Arrays;
import java.util.function.Function;
import org.jspecify.annotations.Nullable;

/** Immutable CEL opaque value representing an IPv4 or IPv6 address ({@code net.IP}). */
@AutoValue
@Immutable
@CheckReturnValue
public abstract class CelIpAddress extends OpaqueValue {

  /** IP address family. */
  enum Family {
    IPV4(32),
    IPV6(128);

    private final int bitLength;

    int bitLength() {
      return bitLength;
    }

    Family(int bitLength) {
      this.bitLength = bitLength;
    }
  }

  enum ParseErrorKind {
    ZONE_NOT_ALLOWED,
    IPV4_MAPPED_NOT_ALLOWED
  }

  static final class ParseError {
    @Nullable ParseErrorKind kind;
    @Nullable String detail;
  }

  /** CEL opaque type for {@code net.IP}. */
  public static final OpaqueType IP_TYPE = OpaqueType.create("net.IP");

  static final int MAX_IP_LENGTH = 45;

  private static final int IPV6_HEXTET_COUNT = 8;
  private static final int MAX_HEXTETS_BEFORE_IPV4 = IPV6_HEXTET_COUNT - 2;
  private static final int MAX_CANONICAL_IPV6_LENGTH = 39;
  private static final long INVALID_IPV4 = -1L;

  /**
   * Parses an ASCII IPv4 dotted-quad or RFC 4291 IPv6 address string.
   *
   * <p>Leading zeros in IPv4 octets, IPv6 zone identifiers ({@code %zone}), and IPv4-mapped IPv6
   * addresses ({@code ::ffff:x.x.x.x}) are rejected.
   *
   * @throws IllegalArgumentException if {@code raw} is not a valid IPv4 or IPv6 literal, contains a
   *     zone identifier, or is an IPv4-mapped IPv6 address
   */
  public static CelIpAddress parse(String raw) {
    return parse(raw, IllegalArgumentException::new);
  }

  private static <E extends RuntimeException> CelIpAddress parse(
      String raw, Function<String, E> exceptionFactory) {
    String checkedRaw = checkNotNull(raw);
    ParseError error = new ParseError();
    CelIpAddress ip = parseRange(checkedRaw, checkedRaw.length(), error);
    if (ip == null) {
      throw exceptionFactory.apply(formatError(checkedRaw, error));
    }
    return ip;
  }

  /** Returns {@code true} if {@code raw} is a valid IPv4 or IPv6 literal. */
  static boolean isValid(String raw) {
    String checkedRaw = checkNotNull(raw);
    return parseRange(checkedRaw, checkedRaw.length(), /* error= */ null) != null;
  }

  @Override
  public CelIpAddress value() {
    return this;
  }

  @Override
  public OpaqueType celType() {
    return IP_TYPE;
  }

  @Override
  public final String toString() {
    return toCanonicalString();
  }

  /** Returns the IP address family ({@link Family#IPV4} or {@link Family#IPV6}). */
  abstract Family family();

  /** Returns {@code true} if the IP address is unspecified ({@code 0.0.0.0} or {@code ::}). */
  boolean isUnspecified() {
    return hi() == 0L && lo() == 0L;
  }

  /**
   * Returns {@code true} if the IP address is a loopback address ({@code 127.0.0.0/8} or {@code
   * ::1}).
   */
  boolean isLoopback() {
    if (family() == Family.IPV4) {
      return (lo() >>> 24) == 127L;
    }
    return hi() == 0L && lo() == 1L;
  }

  /**
   * Returns {@code true} if the IP address is a link-local unicast address ({@code 169.254.0.0/16}
   * or {@code fe80::/10}).
   */
  boolean isLinkLocalUnicast() {
    if (family() == Family.IPV4) {
      return (lo() >>> 24) == 169L && ((lo() >>> 16) & 0xFFL) == 254L;
    }
    // IPv6 fe80::/10: top byte 0xFE and top 2 bits of second byte 0b10 (0x80..0xBF).
    return (hi() >>> 56) == 0xFEL && ((hi() >>> 48) & 0xC0L) == 0x80L;
  }

  /**
   * Returns {@code true} if the IP address is a link-local multicast address ({@code 224.0.0.0/24}
   * or {@code ffX2::/16}, multicast scope {@code 0x2}).
   */
  boolean isLinkLocalMulticast() {
    if (family() == Family.IPV4) {
      return (lo() >>> 24) == 224L && ((lo() >>> 16) & 0xFFL) == 0L && ((lo() >>> 8) & 0xFFL) == 0L;
    }
    // IPv6 ffX2::/16: top byte 0xFF (multicast) and low nibble of second byte 0x2 (link-local).
    return (hi() >>> 56) == 0xFFL && ((hi() >>> 48) & 0x0FL) == 0x02L;
  }

  /**
   * Returns {@code true} if the IP address is a global unicast address (neither unspecified,
   * loopback, multicast, link-local unicast, nor the IPv4 limited broadcast {@code
   * 255.255.255.255}).
   */
  boolean isGlobalUnicast() {
    // Exclude IPv4 limited broadcast 255.255.255.255.
    if (family() == Family.IPV4 && lo() == 0xFFFFFFFFL) {
      return false;
    }
    return !isUnspecified() && !isLoopback() && !isMulticast() && !isLinkLocalUnicast();
  }

  /** Returns the canonical string form of this IP address (RFC 5952 for IPv6). */
  String toCanonicalString() {
    long hi = hi();
    long lo = lo();
    if (family() == Family.IPV4) {
      return ((lo >>> 24) & 0xFFL)
          + "."
          + ((lo >>> 16) & 0xFFL)
          + "."
          + ((lo >>> 8) & 0xFFL)
          + "."
          + (lo & 0xFFL);
    }
    // Unpack the two 64-bit halves (hi and lo) back into eight 16-bit IPv6 hextets in big-endian
    // order.
    int[] hextets = {
      (int) ((hi >>> 48) & 0xFFFFL),
      (int) ((hi >>> 32) & 0xFFFFL),
      (int) ((hi >>> 16) & 0xFFFFL),
      (int) (hi & 0xFFFFL),
      (int) ((lo >>> 48) & 0xFFFFL),
      (int) ((lo >>> 32) & 0xFFFFL),
      (int) ((lo >>> 16) & 0xFFFFL),
      (int) (lo & 0xFFFFL),
    };
    // Initialize [bestStart, bestEnd) to width 1 so strictly '>' only matches runs of >= 2 zero
    // hextets (RFC 5952 section 4.2.2) and breaks ties in favor of the leftmost run (RFC 5952
    // section 4.2.3).
    int bestStart = 0;
    int bestEnd = 1;
    int curLen = 0;
    for (int i = 0; i < IPV6_HEXTET_COUNT; i++) {
      if (hextets[i] == 0) {
        curLen++;
        if (curLen > bestEnd - bestStart) {
          bestStart = i - curLen + 1;
          bestEnd = i + 1;
        }
      } else {
        curLen = 0;
      }
    }

    boolean compress = bestEnd > 1;
    StringBuilder sb = new StringBuilder(MAX_CANONICAL_IPV6_LENGTH);
    for (int i = 0; i < IPV6_HEXTET_COUNT; i++) {
      if (compress && i == bestStart) {
        sb.append("::");
        i = bestEnd - 1;
        continue;
      }
      // Skip leading ':' right after "::" since "::" already includes the separator.
      if (i > 0 && !(compress && i == bestEnd)) {
        sb.append(':');
      }
      sb.append(Integer.toHexString(hextets[i]));
    }
    return sb.toString();
  }

  // Big-endian address bits: IPv4 uses the low 32 bits of lo() with hi() == 0L; IPv6 spans (hi,
  // lo).
  abstract long hi();

  abstract long lo();

  CelIpAddress mask(int prefixLength) {
    if (family() == Family.IPV4) {
      return create(Family.IPV4, 0L, lo() & ipv4Mask(prefixLength));
    }
    return create(Family.IPV6, hi() & ipv6HiMask(prefixLength), lo() & ipv6LoMask(prefixLength));
  }

  boolean matchesPrefix(CelIpAddress other, int prefixLength) {
    if (this.family() != other.family()) {
      return false;
    }
    // XOR isolates differing bits; masking to prefixLength checks prefix equality without
    // allocating masked copies.
    if (family() == Family.IPV4) {
      return ((this.lo() ^ other.lo()) & ipv4Mask(prefixLength)) == 0L;
    }
    return ((this.hi() ^ other.hi()) & ipv6HiMask(prefixLength)) == 0L
        && ((this.lo() ^ other.lo()) & ipv6LoMask(prefixLength)) == 0L;
  }

  static @Nullable CelIpAddress parseRange(String raw, int end, @Nullable ParseError error) {
    if (end > MAX_IP_LENGTH) {
      recordSyntaxError(error, "address too long");
      return null;
    }
    for (int i = 0; i < end; i++) {
      char c = raw.charAt(i);
      if (c == '.') {
        return parseIpv4(raw, end, error);
      } else if (c == ':') {
        return parseIpv6(raw, end, error);
      } else if (c == '%') {
        recordSyntaxError(error, "missing IPv6 address");
        return null;
      }
    }
    recordSyntaxError(error, "unable to parse IP");
    return null;
  }

  static void recordSyntaxError(@Nullable ParseError error, String detail) {
    if (error != null) {
      error.detail = detail;
    }
  }

  static String truncateForError(String raw, int maxLength) {
    return raw.length() <= maxLength ? raw : raw.substring(0, maxLength) + "...";
  }

  private static CelIpAddress create(Family family, long hi, long lo) {
    return new AutoValue_CelIpAddress(family, hi, lo);
  }

  private static @Nullable CelIpAddress parseIpv4(String raw, int end, @Nullable ParseError error) {
    long v4 = parseIpv4Octets(raw, 0, end, error);
    if (v4 == INVALID_IPV4) {
      return null;
    }
    return create(Family.IPV4, 0L, v4);
  }

  private static long parseIpv4Octets(String raw, int start, int end, @Nullable ParseError error) {
    int octet = 0;
    int digits = 0;
    int dotCount = 0;
    long addr = 0;
    for (int i = start; i < end; i++) {
      char c = raw.charAt(i);
      if (c >= '0' && c <= '9') {
        if (digits == 1 && octet == 0) {
          recordSyntaxError(error, "IPv4 field has octet with leading zero");
          return INVALID_IPV4;
        }
        octet = octet * 10 + (c - '0');
        digits++;
        if (octet > 255) {
          recordSyntaxError(error, "IPv4 field has value >255");
          return INVALID_IPV4;
        }
      } else if (c == '.') {
        if (digits == 0) {
          recordSyntaxError(error, "IPv4 field must have at least one digit");
          return INVALID_IPV4;
        }
        if (dotCount == 3) {
          recordSyntaxError(error, "IPv4 address too long");
          return INVALID_IPV4;
        }
        addr = (addr << 8) | octet;
        octet = 0;
        digits = 0;
        dotCount++;
      } else {
        recordSyntaxError(error, "unexpected character");
        return INVALID_IPV4;
      }
    }
    if (dotCount != 3 || digits == 0) {
      recordSyntaxError(error, "IPv4 address too short");
      return INVALID_IPV4;
    }
    return (addr << 8) | octet;
  }

  private static @Nullable CelIpAddress parseIpv6(String raw, int end, @Nullable ParseError error) {
    int[] hextets = new int[IPV6_HEXTET_COUNT];
    int count = 0;
    boolean hasEllipsis = false;
    int ellipsisIndex = 0;
    int i = 0;

    if (raw.charAt(0) == ':') {
      if (end < 2 || raw.charAt(1) != ':') {
        recordSyntaxError(error, "each colon-separated field must have a digit");
        return null;
      }
      hasEllipsis = true;
      i = 2;
    }

    while (i < end) {
      int segStart = i;
      int val = 0;
      int hexDigits = 0;
      boolean hitDot = false;

      while (i < end) {
        char c = raw.charAt(i);
        if (c == ':') {
          break;
        }
        if (c == '.') {
          hitDot = true;
          break;
        }
        if (c == '%') {
          recordDisallowedError(error, ParseErrorKind.ZONE_NOT_ALLOWED);
          return null;
        }
        int digit = parseHexDigit(c);
        if (digit < 0) {
          recordSyntaxError(error, "unexpected character");
          return null;
        }
        if (hexDigits == 4) {
          recordSyntaxError(error, "IPv6 field has too many digits");
          return null;
        }
        val = (val << 4) | digit;
        hexDigits++;
        i++;
      }

      if (hitDot) {
        if (count > MAX_HEXTETS_BEFORE_IPV4) {
          recordSyntaxError(error, "address too long");
          return null;
        }
        long v4 = parseIpv4Octets(raw, segStart, end, error);
        if (v4 == INVALID_IPV4) {
          return null;
        }
        // Split the 32-bit embedded IPv4 address into two 16-bit IPv6 hextets.
        hextets[count++] = (int) ((v4 >>> 16) & 0xFFFFL);
        hextets[count++] = (int) (v4 & 0xFFFFL);
        break;
      }

      if (hexDigits == 0) {
        if (hasEllipsis) {
          recordSyntaxError(error, "multiple :: in IPv6 address");
          return null;
        }
        hasEllipsis = true;
        ellipsisIndex = count;
        i++;
        continue;
      }

      if (count == IPV6_HEXTET_COUNT) {
        recordSyntaxError(error, "address too long");
        return null;
      }
      hextets[count++] = val;

      if (i == end - 1) {
        recordSyntaxError(error, "trailing colon");
        return null;
      }
      i++;
    }

    if (!hasEllipsis) {
      if (count != IPV6_HEXTET_COUNT) {
        recordSyntaxError(error, "address too short");
        return null;
      }
    } else {
      if (count == IPV6_HEXTET_COUNT) {
        recordSyntaxError(error, "address too long for :: compression");
        return null;
      }
      expandIpv6Ellipsis(hextets, count, ellipsisIndex);
    }

    CelIpAddress ip = create(Family.IPV6, packFourHextets(hextets, 0), packFourHextets(hextets, 4));
    if (ip.isIpv4Mapped()) {
      recordDisallowedError(error, ParseErrorKind.IPV4_MAPPED_NOT_ALLOWED);
      return null;
    }
    return ip;
  }

  private static int parseHexDigit(char c) {
    if (c >= '0' && c <= '9') {
      return c - '0';
    }
    if (c >= 'a' && c <= 'f') {
      return 10 + (c - 'a');
    }
    if (c >= 'A' && c <= 'F') {
      return 10 + (c - 'A');
    }
    return -1;
  }

  private static void expandIpv6Ellipsis(int[] hextets, int count, int ellipsisIndex) {
    int zeros = IPV6_HEXTET_COUNT - count;
    System.arraycopy(hextets, ellipsisIndex, hextets, ellipsisIndex + zeros, count - ellipsisIndex);
    Arrays.fill(hextets, ellipsisIndex, ellipsisIndex + zeros, 0);
  }

  private static long packFourHextets(int[] hextets, int offset) {
    return ((long) hextets[offset] << 48)
        | ((long) hextets[offset + 1] << 32)
        | ((long) hextets[offset + 2] << 16)
        | (hextets[offset + 3] & 0xFFFFL);
  }

  private static void recordDisallowedError(@Nullable ParseError error, ParseErrorKind kind) {
    if (error != null) {
      error.kind = kind;
    }
  }

  private static String formatError(String raw, ParseError error) {
    String display = truncateForError(raw, MAX_IP_LENGTH);
    if (error.kind == ParseErrorKind.ZONE_NOT_ALLOWED) {
      return "IP address '" + display + "' with zone value is not allowed";
    }
    if (error.kind == ParseErrorKind.IPV4_MAPPED_NOT_ALLOWED) {
      return "IPv4-mapped IPv6 address '" + display + "' is not allowed";
    }
    return "IP Address '"
        + display
        + "' parse error during conversion from string: "
        + error.detail;
  }

  // IPv4-mapped IPv6 prefix ::ffff:0:0/96.
  private boolean isIpv4Mapped() {
    return hi() == 0L && (lo() >>> 32) == 0xFFFFL;
  }

  // Multicast: 224.0.0.0/4 for IPv4 or ff00::/8 for IPv6.
  private boolean isMulticast() {
    if (family() == Family.IPV4) {
      return ((lo() >>> 24) & 0xF0L) == 0xE0L;
    }
    return (hi() >>> 56) == 0xFFL;
  }

  // Precondition: 0 <= prefixLength <= 32. Uses 64-bit long shift because 32-bit int '>>> 32'
  // masks the shift count mod 32 (JLS 15.19). Upper 32 bits are set to 1; IPv4 lo() always has
  // zero upper 32 bits.
  private static long ipv4Mask(int prefixLength) {
    return ~(0xFFFFFFFFL >>> prefixLength);
  }

  // Precondition: 0 <= prefixLength <= 128. Guards 64 because Java masks long shift counts mod 64
  // (JLS 15.19), which would otherwise wrap '-1L >>> 64' and '-1L << 64' to 0-bit shifts.
  private static long ipv6HiMask(int prefixLength) {
    return prefixLength >= 64 ? -1L : ~(-1L >>> prefixLength);
  }

  // Masks bits 64..127 of an IPv6 address (0 when prefix stays within hi; top prefixLength-64 bits
  // of lo otherwise).
  private static long ipv6LoMask(int prefixLength) {
    return prefixLength <= 64 ? 0L : -1L << (Family.IPV6.bitLength() - prefixLength);
  }

  CelIpAddress() {}
}
