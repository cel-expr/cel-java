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
import dev.cel.extensions.CelIpAddress.Family;
import org.junit.Test;
import org.junit.runner.RunWith;

@RunWith(TestParameterInjector.class)
public final class CelIpAddressTest {

  @Test
  public void parse_null_throwsNullPointerException() {
    assertThrows(NullPointerException.class, () -> CelIpAddress.parse(null));
  }

  @Test
  public void isValid_null_throwsNullPointerException() {
    assertThrows(NullPointerException.class, () -> CelIpAddress.isValid(null));
  }

  @Test
  @TestParameters("{raw: '192.168.1.42'}")
  @TestParameters("{raw: '2001:0DB8:0:0:1:0:0:1'}")
  public void opaqueValue_returnsSelfAndIpType(String raw) {
    CelIpAddress ip = CelIpAddress.parse(raw);

    assertThat(ip.value()).isSameInstanceAs(ip);
    assertThat(ip.celType()).isEqualTo(CelIpAddress.IP_TYPE);
  }

  @Test
  @TestParameters("{raw: '0.0.0.0', expected: IPV4}")
  @TestParameters("{raw: '192.168.1.42', expected: IPV4}")
  @TestParameters("{raw: '::', expected: IPV6}")
  @TestParameters("{raw: '2001:0DB8:0:0:1:0:0:1', expected: IPV6}")
  public void family_returnsExpected(String raw, Family expected) {
    assertThat(CelIpAddress.parse(raw).family()).isEqualTo(expected);
  }

  @Test
  @TestParameters("{raw: '0.0.0.0', canonical: '0.0.0.0'}")
  @TestParameters("{raw: '0.9.0.9', canonical: '0.9.0.9'}")
  @TestParameters("{raw: '192.168.1.42', canonical: '192.168.1.42'}")
  @TestParameters("{raw: '255.255.255.255', canonical: '255.255.255.255'}")
  @TestParameters("{raw: '::', canonical: '::'}")
  @TestParameters("{raw: '::1', canonical: '::1'}")
  @TestParameters("{raw: '0:0:2:3:4:5:6:7', canonical: '::2:3:4:5:6:7'}")
  @TestParameters("{raw: '2001:db8::', canonical: '2001:db8::'}")
  @TestParameters("{raw: '2001:0DB8:0:0:1:0:0:1', canonical: '2001:db8::1:0:0:1'}")
  @TestParameters("{raw: '2001:db8::dead:BEEF', canonical: '2001:db8::dead:beef'}")
  @TestParameters("{raw: '1:2:3:4:5:6:7:8', canonical: '1:2:3:4:5:6:7:8'}")
  @TestParameters("{raw: '2001:db8:0:1:1:1:1:1', canonical: '2001:db8:0:1:1:1:1:1'}")
  @TestParameters("{raw: '2001:0:0:1:2:3:4:5', canonical: '2001::1:2:3:4:5'}")
  @TestParameters("{raw: '2001:0:1:0:2:3:4:5', canonical: '2001:0:1:0:2:3:4:5'}")
  @TestParameters("{raw: '2001:0:0:1:0:0:0:1', canonical: '2001:0:0:1::1'}")
  @TestParameters("{raw: '2001:db8:abcd:ABCD::09af:AF', canonical: '2001:db8:abcd:abcd::9af:af'}")
  @TestParameters("{raw: '::192.168.0.1', canonical: '::c0a8:1'}")
  @TestParameters("{raw: '64:ff9b::192.0.2.1', canonical: '64:ff9b::c000:201'}")
  @TestParameters("{raw: '1:2:3:4:5::192.168.0.1', canonical: '1:2:3:4:5:0:c0a8:1'}")
  @TestParameters("{raw: '1:2:3:4:5:6:192.168.0.1', canonical: '1:2:3:4:5:6:c0a8:1'}")
  @TestParameters("{raw: '1:2:3:4::5:6:7', canonical: '1:2:3:4:0:5:6:7'}")
  @TestParameters(
      "{raw: 'fedc:ba98:7654:fedc:89ab:cdef:0123:ffff',"
          + " canonical: 'fedc:ba98:7654:fedc:89ab:cdef:123:ffff'}")
  @TestParameters("{raw: '::fffe:192.168.0.1', canonical: '::fffe:c0a8:1'}")
  @TestParameters("{raw: '1::ffff:192.168.0.1', canonical: '1::ffff:c0a8:1'}")
  @TestParameters(
      "{raw: 'ffff:ffff:ffff:ffff:ffff:ffff:255.255.255.255',"
          + " canonical: 'ffff:ffff:ffff:ffff:ffff:ffff:ffff:ffff'}")
  public void parse_validIp_canonicalizes(String raw, String canonical) {
    CelIpAddress ip = CelIpAddress.parse(raw);

    assertThat(CelIpAddress.isValid(raw)).isTrue();
    assertThat(ip.toCanonicalString()).isEqualTo(canonical);
    assertThat(ip.toString()).isEqualTo(canonical);
  }

  @Test
  @TestParameters(
      "{raw: 'fe80::1%en0', expectedMsg: \"IP address 'fe80::1%en0' with zone value is not"
          + " allowed\"}")
  @TestParameters(
      "{raw: '::ffff:192.168.0.1', expectedMsg: \"IPv4-mapped IPv6 address '::ffff:192.168.0.1' is"
          + " not allowed\"}")
  @TestParameters(
      "{raw: 'not-an-ip', expectedMsg: \"IP Address 'not-an-ip' parse error during conversion from"
          + " string: unable to parse IP\"}")
  @TestParameters(
      "{raw: 'ffff:ffff:ffff:ffff:ffff:ffff:255.255.255.256',"
          + " expectedMsg: \"IP Address 'ffff:ffff:ffff:ffff:ffff:ffff:255.255.255.256' parse"
          + " error during conversion from string: IPv4 field has value >255\"}")
  @TestParameters(
      "{raw: '0123456789012345678901234567890123456789012345',"
          + " expectedMsg: \"IP Address '012345678901234567890123456789012345678901234...' parse"
          + " error during conversion from string: address too long\"}")
  public void parse_disallowedOrMalformedIp_formatsExactMessage(String raw, String expectedMsg) {
    IllegalArgumentException thrown =
        assertThrows(IllegalArgumentException.class, () -> CelIpAddress.parse(raw));

    assertThat(CelIpAddress.isValid(raw)).isFalse();
    assertThat(thrown).hasMessageThat().isEqualTo(expectedMsg);
  }

  @Test
  public void parse_oversizedInput_truncatesAndRejects() {
    String oversized = Strings.repeat("a", 1000);

    IllegalArgumentException thrown =
        assertThrows(IllegalArgumentException.class, () -> CelIpAddress.parse(oversized));

    assertThat(CelIpAddress.isValid(oversized)).isFalse();
    assertThat(thrown)
        .hasMessageThat()
        .isEqualTo(
            "IP Address '"
                + Strings.repeat("a", 45)
                + "...' parse error during conversion from string: address too long");
  }

  @Test
  @TestParameters("{raw: '', errSubstr: 'unable to parse IP'}")
  @TestParameters("{raw: 'notanip', errSubstr: 'unable to parse IP'}")
  @TestParameters("{raw: 'not-an-ip', errSubstr: 'unable to parse IP'}")
  @TestParameters("{raw: '%eth0', errSubstr: 'missing IPv6 address'}")
  @TestParameters("{raw: '%::1', errSubstr: 'missing IPv6 address'}")
  @TestParameters("{raw: '01.2.3.4', errSubstr: 'leading zero'}")
  @TestParameters("{raw: '256.0.0.1', errSubstr: '>255'}")
  @TestParameters("{raw: '999.999.999.999', errSubstr: '>255'}")
  @TestParameters("{raw: '.1.2.3', errSubstr: 'at least one digit'}")
  @TestParameters("{raw: '1..2.3.4', errSubstr: 'at least one digit'}")
  @TestParameters("{raw: '1.2.3.4.5', errSubstr: 'too long'}")
  @TestParameters("{raw: '1.2.3.a', errSubstr: 'unexpected character'}")
  @TestParameters("{raw: '1.2.3.-1', errSubstr: 'unexpected character'}")
  @TestParameters("{raw: '1.2.3.4:80', errSubstr: 'unexpected character'}")
  @TestParameters("{raw: '1.2.3.4%eth0', errSubstr: 'unexpected character'}")
  @TestParameters("{raw: '1.2.3', errSubstr: 'too short'}")
  @TestParameters("{raw: '1.2.3.', errSubstr: 'too short'}")
  @TestParameters("{raw: ':', errSubstr: 'must have a digit'}")
  @TestParameters("{raw: ':1:2:3:4:5:6:7', errSubstr: 'must have a digit'}")
  @TestParameters("{raw: '20011::1', errSubstr: 'too many digits'}")
  @TestParameters("{raw: '0:0:0:0:0:ffff:0:00000', errSubstr: 'too many digits'}")
  @TestParameters("{raw: '2001:db8::!', errSubstr: 'unexpected character'}")
  @TestParameters("{raw: '2001:db8::;', errSubstr: 'unexpected character'}")
  @TestParameters("{raw: '2001:db8::@', errSubstr: 'unexpected character'}")
  @TestParameters("{raw: '2001:db8::`', errSubstr: 'unexpected character'}")
  @TestParameters("{raw: '2001:db8::G', errSubstr: 'unexpected character'}")
  @TestParameters("{raw: '2001:db8::g', errSubstr: 'unexpected character'}")
  @TestParameters("{raw: '2001:db8::/', errSubstr: 'unexpected character'}")
  @TestParameters("{raw: 'gggg::1%en0', errSubstr: 'unexpected character'}")
  @TestParameters("{raw: '::%eth0', errSubstr: 'with zone value is not allowed'}")
  @TestParameters("{raw: '::1%eth0', errSubstr: 'with zone value is not allowed'}")
  @TestParameters("{raw: 'fe80::1%', errSubstr: 'with zone value is not allowed'}")
  @TestParameters("{raw: 'fe80::1%en0', errSubstr: 'with zone value is not allowed'}")
  @TestParameters("{raw: '2001:db8::1.2.3.4%eth0', errSubstr: 'unexpected character'}")
  @TestParameters("{raw: '::ffff:192.0.2.1', errSubstr: 'IPv4-mapped IPv6 address'}")
  @TestParameters("{raw: '::ffff:192.168.0.1', errSubstr: 'IPv4-mapped IPv6 address'}")
  @TestParameters("{raw: '::ffff:c0a8:1', errSubstr: 'IPv4-mapped IPv6 address'}")
  @TestParameters("{raw: '::ffff:192.168.0.1%en0', errSubstr: 'unexpected character'}")
  @TestParameters("{raw: '1:2:3:4:5:6:7:1.2.3.4', errSubstr: 'address too long'}")
  @TestParameters("{raw: '1:2:3:4:5:6::1.2.3.4', errSubstr: 'too long for :: compression'}")
  @TestParameters("{raw: '1:2:3:4:5:192.168.0.1', errSubstr: 'address too short'}")
  @TestParameters("{raw: '2001::db8::1', errSubstr: 'multiple ::'}")
  @TestParameters("{raw: ':::', errSubstr: 'multiple ::'}")
  @TestParameters("{raw: '1:2:3:4:5:6:7:8:9', errSubstr: 'address too long'}")
  @TestParameters("{raw: '2001:db8:1:', errSubstr: 'trailing colon'}")
  @TestParameters("{raw: '2001:db8::1:', errSubstr: 'trailing colon'}")
  @TestParameters("{raw: '1:2:3:4:5:6:7', errSubstr: 'address too short'}")
  @TestParameters("{raw: '::1:2:3:4:5:6:7:8', errSubstr: 'too long for :: compression'}")
  @TestParameters("{raw: '1:2:3:4::5:6:7:8', errSubstr: 'too long for :: compression'}")
  public void parse_invalidIp_throwsIllegalArgumentException(String raw, String errSubstr) {
    IllegalArgumentException thrown =
        assertThrows(IllegalArgumentException.class, () -> CelIpAddress.parse(raw));

    assertThat(CelIpAddress.isValid(raw)).isFalse();
    assertThat(thrown).hasMessageThat().contains(errSubstr);
  }

  @Test
  @TestParameters("{raw: '0.0.0.0', expected: true}")
  @TestParameters("{raw: '0.0.0.1', expected: false}")
  @TestParameters("{raw: '::', expected: true}")
  @TestParameters("{raw: '::1', expected: false}")
  @TestParameters("{raw: '2001:db8::', expected: false}")
  public void isUnspecified_returnsExpected(String raw, boolean expected) {
    assertThat(CelIpAddress.parse(raw).isUnspecified()).isEqualTo(expected);
  }

  @Test
  @TestParameters("{raw: '126.255.255.255', expected: false}")
  @TestParameters("{raw: '127.0.0.1', expected: true}")
  @TestParameters("{raw: '127.255.255.254', expected: true}")
  @TestParameters("{raw: '128.0.0.1', expected: false}")
  @TestParameters("{raw: '::1', expected: true}")
  @TestParameters("{raw: '::2', expected: false}")
  @TestParameters("{raw: '2001:db8::1', expected: false}")
  public void isLoopback_returnsExpected(String raw, boolean expected) {
    assertThat(CelIpAddress.parse(raw).isLoopback()).isEqualTo(expected);
  }

  @Test
  @TestParameters("{raw: '169.254.1.1', expected: true}")
  @TestParameters("{raw: '169.255.0.1', expected: false}")
  @TestParameters("{raw: '170.254.1.1', expected: false}")
  @TestParameters("{raw: '192.168.0.1', expected: false}")
  @TestParameters("{raw: 'fe80::1', expected: true}")
  @TestParameters("{raw: 'febf::1', expected: true}")
  @TestParameters("{raw: 'fe00::1', expected: false}")
  @TestParameters("{raw: 'fec0::1', expected: false}")
  @TestParameters("{raw: 'fd80::1', expected: false}")
  @TestParameters("{raw: 'fd00::1', expected: false}")
  public void isLinkLocalUnicast_returnsExpected(String raw, boolean expected) {
    assertThat(CelIpAddress.parse(raw).isLinkLocalUnicast()).isEqualTo(expected);
  }

  @Test
  @TestParameters("{raw: '224.0.0.1', expected: true}")
  @TestParameters("{raw: '224.0.1.1', expected: false}")
  @TestParameters("{raw: '224.1.0.1', expected: false}")
  @TestParameters("{raw: '239.0.0.1', expected: false}")
  @TestParameters("{raw: 'ff02::1', expected: true}")
  @TestParameters("{raw: 'ff12::1', expected: true}")
  @TestParameters("{raw: 'ff05::1', expected: false}")
  @TestParameters("{raw: 'fe02::1', expected: false}")
  @TestParameters("{raw: 'fe80::1', expected: false}")
  public void isLinkLocalMulticast_returnsExpected(String raw, boolean expected) {
    assertThat(CelIpAddress.parse(raw).isLinkLocalMulticast()).isEqualTo(expected);
  }

  @Test
  @TestParameters("{raw: '255.255.255.255', expected: false}")
  @TestParameters("{raw: '0.0.0.0', expected: false}")
  @TestParameters("{raw: '127.0.0.1', expected: false}")
  @TestParameters("{raw: '224.0.0.1', expected: false}")
  @TestParameters("{raw: '239.255.255.255', expected: false}")
  @TestParameters("{raw: '169.254.0.1', expected: false}")
  @TestParameters("{raw: '192.168.1.1', expected: true}")
  @TestParameters("{raw: '::', expected: false}")
  @TestParameters("{raw: '::1', expected: false}")
  @TestParameters("{raw: 'ff00::1', expected: false}")
  @TestParameters("{raw: 'fe80::1', expected: false}")
  @TestParameters("{raw: '::ffff:ffff', expected: true}")
  @TestParameters("{raw: '2001:db8::1', expected: true}")
  public void isGlobalUnicast_returnsExpected(String raw, boolean expected) {
    assertThat(CelIpAddress.parse(raw).isGlobalUnicast()).isEqualTo(expected);
  }

  @Test
  @TestParameters("{first: '0.0.0.0', second: '0.0.0.0'}")
  @TestParameters("{first: '::', second: '0:0:0:0:0:0:0:0'}")
  @TestParameters("{first: '::1', second: '0:0:0:0:0:0:0:1'}")
  @TestParameters("{first: '2001:db8::1', second: '2001:DB8::1'}")
  @TestParameters("{first: '2001:db8::1', second: '2001:0db8:0:0:0:0:0:1'}")
  public void equalsAndHashCode_equalAddresses_areEqual(String first, String second) {
    new EqualsTester()
        .addEqualityGroup(CelIpAddress.parse(first), CelIpAddress.parse(second))
        .testEquals();
  }

  @Test
  @TestParameters("{first: '0.0.0.0', second: '::'}")
  @TestParameters("{first: '0.0.0.0', second: '0.0.0.1'}")
  @TestParameters("{first: '0.0.0.1', second: '::1'}")
  @TestParameters("{first: '2001:db8::1', second: '2001:db8::2'}")
  @TestParameters("{first: '2001:db8::1', second: '2001:db9::1'}")
  public void equalsAndHashCode_distinctAddresses_areNotEqual(String first, String second) {
    new EqualsTester()
        .addEqualityGroup(CelIpAddress.parse(first))
        .addEqualityGroup(CelIpAddress.parse(second))
        .testEquals();
  }
}
