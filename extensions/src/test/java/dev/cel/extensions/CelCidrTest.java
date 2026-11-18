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

import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;

import com.google.common.base.Strings;
import com.google.common.testing.EqualsTester;
import com.google.testing.junit.testparameterinjector.TestParameterInjector;
import com.google.testing.junit.testparameterinjector.TestParameters;
import org.junit.Test;
import org.junit.runner.RunWith;

@RunWith(TestParameterInjector.class)
public final class CelCidrTest {

  @Test
  public void parse_null_throwsNullPointerException() {
    assertThrows(NullPointerException.class, () -> CelCidr.parse(null));
  }

  @Test
  public void isValid_null_throwsNullPointerException() {
    assertThrows(NullPointerException.class, () -> CelCidr.isValid(null));
  }

  @Test
  public void containsIp_null_throwsNullPointerException() {
    CelCidr cidr = CelCidr.parse("10.0.0.0/8");

    assertThrows(NullPointerException.class, () -> cidr.containsIp(null));
  }

  @Test
  public void containsCidr_null_throwsNullPointerException() {
    CelCidr cidr = CelCidr.parse("10.0.0.0/8");

    assertThrows(NullPointerException.class, () -> cidr.containsCidr(null));
  }

  @Test
  @TestParameters("{raw: '192.168.1.5/24'}")
  @TestParameters("{raw: '2001:0DB8::1/64'}")
  public void opaqueValue_returnsSelfAndCidrType(String raw) {
    CelCidr cidr = CelCidr.parse(raw);

    assertThat(cidr.value()).isSameInstanceAs(cidr);
    assertThat(cidr.celType()).isEqualTo(CelCidr.CIDR_TYPE);
  }

  @Test
  @TestParameters(
      "{raw: '0.0.0.0/0', expectedIp: '0.0.0.0', expectedPrefix: 0, canonical: '0.0.0.0/0'}")
  @TestParameters(
      "{raw: '10.0.0.9/9', expectedIp: '10.0.0.9', expectedPrefix: 9, canonical: '10.0.0.9/9'}")
  @TestParameters(
      "{raw: '192.168.1.5/24', expectedIp: '192.168.1.5', expectedPrefix: 24,"
          + " canonical: '192.168.1.5/24'}")
  @TestParameters(
      "{raw: '192.168.1.5/32', expectedIp: '192.168.1.5', expectedPrefix: 32,"
          + " canonical: '192.168.1.5/32'}")
  @TestParameters("{raw: '::/0', expectedIp: '::', expectedPrefix: 0, canonical: '::/0'}")
  @TestParameters(
      "{raw: '2001:0DB8::1/64', expectedIp: '2001:db8::1', expectedPrefix: 64,"
          + " canonical: '2001:db8::1/64'}")
  @TestParameters(
      "{raw: '2001:db8::dead:beef/128', expectedIp: '2001:db8::dead:beef', expectedPrefix: 128,"
          + " canonical: '2001:db8::dead:beef/128'}")
  @TestParameters(
      "{raw: 'ffff:ffff:ffff:ffff:ffff:ffff:255.255.255.255/128',"
          + " expectedIp: 'ffff:ffff:ffff:ffff:ffff:ffff:ffff:ffff', expectedPrefix: 128,"
          + " canonical: 'ffff:ffff:ffff:ffff:ffff:ffff:ffff:ffff/128'}")
  public void parse_validCidr_returnsExpectedFieldsAndCanonicalString(
      String raw, String expectedIp, int expectedPrefix, String canonical) {
    CelCidr cidr = CelCidr.parse(raw);

    assertThat(CelCidr.isValid(raw)).isTrue();
    assertThat(cidr.ip()).isEqualTo(CelIpAddress.parse(expectedIp));
    assertThat(cidr.prefixLength()).isEqualTo(expectedPrefix);
    assertThat(cidr.toCanonicalString()).isEqualTo(canonical);
    assertThat(cidr.toString()).isEqualTo(canonical);
  }

  @Test
  @TestParameters("{raw: '192.168.1.5/0', expected: '0.0.0.0/0'}")
  @TestParameters("{raw: '10.0.0.9/9', expected: '10.0.0.0/9'}")
  @TestParameters("{raw: '192.168.1.5/24', expected: '192.168.1.0/24'}")
  @TestParameters("{raw: '10.0.0.9/29', expected: '10.0.0.8/29'}")
  @TestParameters("{raw: '192.168.1.5/32', expected: '192.168.1.5/32'}")
  @TestParameters("{raw: '2001:db8::1/0', expected: '::/0'}")
  @TestParameters("{raw: '2001:db8:abcd::1/32', expected: '2001:db8::/32'}")
  @TestParameters("{raw: '2001:db8:0:3::/63', expected: '2001:db8:0:2::/63'}")
  @TestParameters("{raw: '2001:db8:1:2:3:4:5:6/64', expected: '2001:db8:1:2::/64'}")
  @TestParameters("{raw: '2001:db8::ffff:0:0:0/65', expected: '2001:db8::8000:0:0:0/65'}")
  @TestParameters("{raw: '2001:db8::1234:dead:beef/96', expected: '2001:db8::1234:0:0/96'}")
  @TestParameters("{raw: '2001:db8::dead:beef/112', expected: '2001:db8::dead:0/112'}")
  @TestParameters("{raw: '2001:db8::dead:beef/128', expected: '2001:db8::dead:beef/128'}")
  public void masked_zerosHostBitsAcrossBoundaries(String raw, String expected) {
    CelCidr masked = CelCidr.parse(raw).masked();

    assertThat(masked).isEqualTo(CelCidr.parse(expected));
    assertThat(masked.isMask()).isTrue();
  }

  @Test
  @TestParameters("{raw: '0.0.0.0/0', expected: true}")
  @TestParameters("{raw: '192.168.1.0/24', expected: true}")
  @TestParameters("{raw: '192.168.1.5/24', expected: false}")
  @TestParameters("{raw: '192.168.1.5/32', expected: true}")
  @TestParameters("{raw: '::/0', expected: true}")
  @TestParameters("{raw: '2001:db8:0:2::/63', expected: true}")
  @TestParameters("{raw: '2001:db8:0:3::/63', expected: false}")
  @TestParameters("{raw: '2001:db8::/64', expected: true}")
  @TestParameters("{raw: '2001:db8::1/64', expected: false}")
  @TestParameters("{raw: '2001:db8::8000:0:0:0/65', expected: true}")
  @TestParameters("{raw: '2001:db8::ffff:0:0:0/65', expected: false}")
  @TestParameters("{raw: '2001:db8::dead:beef/128', expected: true}")
  public void isMask_returnsExpected(String raw, boolean expected) {
    assertThat(CelCidr.parse(raw).isMask()).isEqualTo(expected);
  }

  @Test
  @TestParameters("{cidr: '0.0.0.0/0', ip: '192.168.1.1', expected: true}")
  @TestParameters("{cidr: '0.0.0.0/0', ip: '::1', expected: false}")
  @TestParameters("{cidr: '192.168.1.5/24', ip: '192.168.1.200', expected: true}")
  @TestParameters("{cidr: '192.168.1.5/24', ip: '192.168.2.1', expected: false}")
  @TestParameters(
      "{cidr: '2001:db8:1:2::/64', ip: '2001:db8:1:2:ffff:ffff:ffff:ffff', expected: true}")
  @TestParameters("{cidr: '2001:db8:1:2::/64', ip: '2001:db8:1:3::', expected: false}")
  @TestParameters("{cidr: '2001:db8::dead:0/112', ip: '2001:db8::dead:beef', expected: true}")
  @TestParameters("{cidr: '2001:db8::dead:0/112', ip: '2001:db8::beef:0', expected: false}")
  @TestParameters("{cidr: '2001:db8::dead:0/112', ip: '2001:db9::dead:0', expected: false}")
  public void containsIp_matchesNetworkPrefix(String cidr, String ip, boolean expected) {
    assertThat(CelCidr.parse(cidr).containsIp(CelIpAddress.parse(ip))).isEqualTo(expected);
  }

  @Test
  @TestParameters("{parent: '0.0.0.0/0', child: '::/0', expected: false}")
  @TestParameters("{parent: '::/0', child: '0.0.0.0/0', expected: false}")
  @TestParameters("{parent: '10.0.0.0/16', child: '10.0.0.0/8', expected: false}")
  @TestParameters("{parent: '10.0.0.0/8', child: '11.0.0.0/16', expected: false}")
  @TestParameters("{parent: '192.168.0.0/24', child: '192.168.0.5/24', expected: true}")
  @TestParameters("{parent: '10.0.0.5/8', child: '10.1.2.0/24', expected: true}")
  @TestParameters("{parent: '2001:db8::/64', child: '2001:db8::8000:0:0:0/65', expected: true}")
  @TestParameters("{parent: '2001:db8::8000:0:0:0/65', child: '2001:db8::/64', expected: false}")
  @TestParameters("{parent: '2001:db8::1/64', child: '2001:db8::dead:beef/112', expected: true}")
  @TestParameters("{parent: '2001:db8::/65', child: '2001:db8::8000:0:0:0/65', expected: false}")
  public void containsCidr_checksPrefixWidthAndContainment(
      String parent, String child, boolean expected) {
    assertThat(CelCidr.parse(parent).containsCidr(CelCidr.parse(child))).isEqualTo(expected);
  }

  @Test
  @TestParameters(
      "{raw: 'fe80::1%/64', expectedMsg: \"CIDR 'fe80::1%/64' with zone value is not allowed\"}")
  @TestParameters(
      "{raw: 'fe80::1%en0/64', expectedMsg: \"CIDR 'fe80::1%en0/64' with zone value is not"
          + " allowed\"}")
  @TestParameters(
      "{raw: 'fe80::1%en0/999', expectedMsg: \"CIDR 'fe80::1%en0/999' with zone value is not"
          + " allowed\"}")
  @TestParameters(
      "{raw: '::ffff:192.168.0.1/24', expectedMsg: \"IPv4-mapped IPv6 address"
          + " '::ffff:192.168.0.1/24' is not allowed\"}")
  @TestParameters(
      "{raw: '::ffff:192.168.0.1/999', expectedMsg: \"IPv4-mapped IPv6 address"
          + " '::ffff:192.168.0.1/999' is not allowed\"}")
  @TestParameters(
      "{raw: 'ffff:ffff:ffff:ffff:ffff:ffff:255.255.255.255/129',"
          + " expectedMsg: \"CIDR 'ffff:ffff:ffff:ffff:ffff:ffff:255.255.255.255/129' parse error"
          + " during conversion from string: prefix length out of range\"}")
  @TestParameters(
      "{raw: 'ffff:ffff:ffff:ffff:ffff:ffff:255.255.255.2550/1',"
          + " expectedMsg: \"CIDR 'ffff:ffff:ffff:ffff:ffff:ffff:255.255.255.2550/1' parse error"
          + " during conversion from string: address too long\"}")
  @TestParameters(
      "{raw: '01234567890123456789012345678901234567890123456789',"
          + " expectedMsg: \"CIDR '0123456789012345678901234567890123456789012345678...' parse"
          + " error during conversion from string: CIDR too long\"}")
  public void parse_disallowedOrBoundaryCidr_formatsExactMessage(String raw, String expectedMsg) {
    IllegalArgumentException thrown =
        assertThrows(IllegalArgumentException.class, () -> CelCidr.parse(raw));

    assertThat(CelCidr.isValid(raw)).isFalse();
    assertThat(thrown).hasMessageThat().isEqualTo(expectedMsg);
  }

  @Test
  public void parse_oversizedInput_truncatesAndRejects() {
    String oversized = Strings.repeat("a", 1000);

    IllegalArgumentException thrown =
        assertThrows(IllegalArgumentException.class, () -> CelCidr.parse(oversized));

    assertThat(CelCidr.isValid(oversized)).isFalse();
    assertThat(thrown)
        .hasMessageThat()
        .isEqualTo(
            "CIDR '"
                + Strings.repeat("a", 49)
                + "...' parse error during conversion from string: CIDR too long");
  }

  @Test
  @TestParameters("{raw: '1.2.3.4', errSubstr: \"no '/'\"}")
  @TestParameters("{raw: 'invalid/24', errSubstr: 'unable to parse IP'}")
  @TestParameters("{raw: '/24', errSubstr: 'unable to parse IP'}")
  @TestParameters("{raw: '999.0.0.1/24', errSubstr: 'IPv4 field has value >255'}")
  @TestParameters("{raw: '10.0.0.0/8/16', errSubstr: 'unexpected character'}")
  @TestParameters("{raw: '192.168.0.0/', errSubstr: 'empty prefix'}")
  @TestParameters("{raw: '2001:db8::/', errSubstr: 'empty prefix'}")
  @TestParameters("{raw: '10.0.0.0/08', errSubstr: 'prefix length has leading zero'}")
  @TestParameters("{raw: '10.0.0.0/00', errSubstr: 'prefix length has leading zero'}")
  @TestParameters("{raw: '10.0.0.0/1000', errSubstr: 'prefix length out of range'}")
  @TestParameters("{raw: 'fe80::1/64%en0', errSubstr: 'invalid prefix length'}")
  @TestParameters("{raw: '10.0.0.0/-1', errSubstr: 'invalid prefix length'}")
  @TestParameters("{raw: '10.0.0.0/:', errSubstr: 'invalid prefix length'}")
  @TestParameters("{raw: '10.0.0.0/2a', errSubstr: 'invalid prefix length'}")
  @TestParameters("{raw: '10.0.0.0/33', errSubstr: 'prefix length out of range'}")
  @TestParameters("{raw: '2001:db8::/129', errSubstr: 'prefix length out of range'}")
  public void parse_invalidCidr_throwsIllegalArgumentException(String raw, String errSubstr) {
    IllegalArgumentException thrown =
        assertThrows(IllegalArgumentException.class, () -> CelCidr.parse(raw));

    assertThat(CelCidr.isValid(raw)).isFalse();
    assertThat(thrown)
        .hasMessageThat()
        .startsWith("CIDR '" + raw + "' parse error during conversion from string: ");
    assertThat(thrown).hasMessageThat().contains(errSubstr);
    assertThat(thrown).hasMessageThat().doesNotContain("IP Address '");
  }

  @Test
  @TestParameters("{first: '0.0.0.0/0', second: '0.0.0.0/0'}")
  @TestParameters("{first: '::/0', second: '0:0:0:0:0:0:0:0/0'}")
  @TestParameters("{first: '2001:db8::/32', second: '2001:DB8::/32'}")
  @TestParameters("{first: '2001:db8::/32', second: '2001:0db8:0:0:0:0:0:0/32'}")
  public void equalsAndHashCode_equalCidrs_areEqual(String first, String second) {
    new EqualsTester().addEqualityGroup(CelCidr.parse(first), CelCidr.parse(second)).testEquals();
  }

  @Test
  @TestParameters("{first: '0.0.0.0/0', second: '::/0'}")
  @TestParameters("{first: '10.0.0.0/8', second: '10.0.0.0/16'}")
  @TestParameters("{first: '10.0.0.0/8', second: '10.0.0.1/8'}")
  @TestParameters("{first: '2001:db8::/32', second: '2001:db9::/32'}")
  public void equalsAndHashCode_distinctCidrs_areNotEqual(String first, String second) {
    new EqualsTester()
        .addEqualityGroup(CelCidr.parse(first))
        .addEqualityGroup(CelCidr.parse(second))
        .testEquals();
  }

  @Test
  public void equals_ipAddress_isNotEqual() {
    new EqualsTester()
        .addEqualityGroup(CelCidr.parse("10.0.0.0/8"))
        .addEqualityGroup(CelIpAddress.parse("10.0.0.0"))
        .testEquals();
  }
}
