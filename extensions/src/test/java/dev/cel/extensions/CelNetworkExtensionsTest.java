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
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.testing.junit.testparameterinjector.TestParameter;
import com.google.testing.junit.testparameterinjector.TestParameterInjector;
import com.google.testing.junit.testparameterinjector.TestParameters;
import dev.cel.bundle.Cel;
import dev.cel.bundle.CelFactory;
import dev.cel.common.CelAbstractSyntaxTree;
import dev.cel.common.CelErrorCode;
import dev.cel.common.CelException;
import dev.cel.common.CelFunctionDecl;
import dev.cel.common.CelOptions;
import dev.cel.common.CelValidationException;
import dev.cel.common.CelVarDecl;
import dev.cel.common.exceptions.CelBadFormatException;
import dev.cel.common.types.CelTypeProvider;
import dev.cel.common.types.DefaultTypeProvider;
import dev.cel.common.types.TypeType;
import dev.cel.compiler.CelCompiler;
import dev.cel.compiler.CelCompilerFactory;
import dev.cel.runtime.CelEvaluationException;
import dev.cel.runtime.CelLiteRuntime;
import dev.cel.runtime.CelLiteRuntimeFactory;
import dev.cel.runtime.CelRuntime;
import dev.cel.runtime.CelRuntimeBuilder;
import dev.cel.runtime.CelRuntimeFactory;
import dev.cel.runtime.CelStandardFunctions;
import java.util.Map;
import java.util.Set;
import org.junit.Assume;
import org.junit.Test;
import org.junit.runner.RunWith;

@RunWith(TestParameterInjector.class)
public final class CelNetworkExtensionsTest {

  @TestParameter boolean isParseOnly;

  private final Cel cel =
      CelFactory.plannerCelBuilder()
          .addCompilerLibraries(CelExtensions.network())
          .addRuntimeLibraries(CelExtensions.network())
          .build();

  @Test
  public void library() {
    CelExtensionLibrary<?> library =
        CelExtensions.getExtensionLibrary("network", CelOptions.DEFAULT);
    assertThat(library.name()).isEqualTo("network");
    assertThat(library.latest().version()).isEqualTo(1);
    assertThat(library.version(0).version()).isEqualTo(0);
    assertThat(library.version(0).functions().stream().map(CelFunctionDecl::name))
        .containsExactly(
            "cidr",
            "containsCIDR",
            "containsIP",
            "family",
            "ip",
            "ip.isCanonical",
            "isCIDR",
            "isGlobalUnicast",
            "isIP",
            "isLinkLocalMulticast",
            "isLinkLocalUnicast",
            "isLoopback",
            "isMask",
            "isUnspecified",
            "masked",
            "prefixLength",
            "string");
    assertThat(library.version(1).variables().stream().map(CelVarDecl::name))
        .containsExactly("net.IP", "net.CIDR");
    assertThat(library.version(1).macros()).isEmpty();
  }

  @Test
  public void defaultTypeProvider_omitsNetworkTypes() {
    DefaultTypeProvider defaultProvider = DefaultTypeProvider.getInstance();

    assertThat(defaultProvider.findType("net.IP")).isEmpty();
    assertThat(defaultProvider.findType("net.CIDR")).isEmpty();
    assertThat(defaultProvider.types()).doesNotContain(CelIpAddress.IP_TYPE);
    assertThat(defaultProvider.types()).doesNotContain(CelCidr.CIDR_TYPE);
  }

  @Test
  public void compilerWithoutNetwork_omitsNetworkTypes() {
    CelCompiler compilerWithoutNetwork = CelCompilerFactory.standardCelCompilerBuilder().build();

    assertThat(compilerWithoutNetwork.getTypeProvider().findType("net.IP")).isEmpty();
    assertThat(compilerWithoutNetwork.getTypeProvider().findType("net.CIDR")).isEmpty();
    assertThat(compilerWithoutNetwork.getTypeProvider().types())
        .doesNotContain(CelIpAddress.IP_TYPE);
    assertThat(compilerWithoutNetwork.getTypeProvider().types()).doesNotContain(CelCidr.CIDR_TYPE);
  }

  @Test
  public void compilerWithNetwork_registersNetworkTypes() {
    CelCompiler compilerWithNetwork =
        CelCompilerFactory.standardCelCompilerBuilder()
            .addLibraries(CelNetworkCompilerLibrary.network())
            .build();

    assertThat(compilerWithNetwork.getTypeProvider().findType("net.IP"))
        .hasValue(CelIpAddress.IP_TYPE);
    assertThat(compilerWithNetwork.getTypeProvider().findType("net.CIDR"))
        .hasValue(CelCidr.CIDR_TYPE);
    assertThat(compilerWithNetwork.getTypeProvider().findType("net.Unknown")).isEmpty();
    assertThat(compilerWithNetwork.getTypeProvider().types())
        .containsAtLeast(CelIpAddress.IP_TYPE, CelCidr.CIDR_TYPE);
  }

  @Test
  public void networkTypeProvider_containsNetworkTypes() {
    CelTypeProvider networkTypeProvider = CelNetworkTypeProvider.INSTANCE;

    assertThat(networkTypeProvider.findType("net.IP")).hasValue(CelIpAddress.IP_TYPE);
    assertThat(networkTypeProvider.findType("net.CIDR")).hasValue(CelCidr.CIDR_TYPE);
    assertThat(networkTypeProvider.findType("net.Unknown")).isEmpty();
    assertThat(networkTypeProvider.types())
        .containsExactly(CelIpAddress.IP_TYPE, CelCidr.CIDR_TYPE);
  }

  @Test
  @TestParameters("{expr: \"ip('127.0.0.1') == ip('127.0.0.1')\", expected: true}")
  @TestParameters("{expr: \"ip('2001:db8::1') == ip('2001:DB8::1')\", expected: true}")
  @TestParameters("{expr: \"ip('127.0.0.1') == ip('1.2.3.4')\", expected: false}")
  @TestParameters("{expr: \"ip('127.0.0.1') != ip('1.2.3.4')\", expected: true}")
  @TestParameters("{expr: \"ip('192.168.0.1') != ip('2001:db8::1')\", expected: true}")
  @TestParameters("{expr: \"ip('0.0.0.0') != ip('::')\", expected: true}")
  @TestParameters("{expr: \"ip('0.0.0.1') != ip('::1')\", expected: true}")
  @TestParameters("{expr: \"ip('::') != ip('::ffff')\", expected: true}")
  @TestParameters("{expr: \"dyn(ip('0.0.0.0')) != dyn(ip('::'))\", expected: true}")
  @TestParameters("{expr: \"dyn(ip('10.0.0.1')) != '10.0.0.1'\", expected: true}")
  @TestParameters("{expr: \"type(dyn(ip('10.0.0.1'))) == net.IP\", expected: true}")
  @TestParameters("{expr: \"type(ip('192.168.0.1')) == net.IP\", expected: true}")
  public void ipEqualityAndType_evaluatesExpected(String expr, boolean expected) throws Exception {
    assertThat(eval(expr)).isEqualTo(expected);
  }

  @Test
  @TestParameters("{expr: \"ip.isCanonical('127.0.0.1')\", expected: true}")
  @TestParameters("{expr: \"ip.isCanonical('2001:db8:0:0:0:0:0:1')\", expected: false}")
  @TestParameters("{expr: \"ip.isCanonical('2001:db8::1')\", expected: true}")
  @TestParameters("{expr: \"ip.isCanonical('2001:DB8::1')\", expected: false}")
  @TestParameters("{expr: \"ip.isCanonical('2001:db8:0:1::1')\", expected: true}")
  @TestParameters("{expr: \"ip.isCanonical('2001:db8::1:1:1:1:1')\", expected: false}")
  @TestParameters("{expr: \"ip.isCanonical('2001:db8:0:1:1:1:1:1')\", expected: true}")
  @TestParameters("{expr: \"ip.isCanonical('::')\", expected: true}")
  @TestParameters(
      "{expr: \"ip.isCanonical('ffff:ffff:ffff:ffff:ffff:ffff:255.255.255.255')\", expected:"
          + " false}")
  public void ipIsCanonical_evaluatesExpected(String expr, boolean expected) throws Exception {
    assertThat(eval(expr)).isEqualTo(expected);
  }

  @Test
  @TestParameters("{expr: \"ip('8.8.8.8').isGlobalUnicast()\", expected: true}")
  @TestParameters("{expr: \"ip('192.168.0.1').isGlobalUnicast()\", expected: true}")
  @TestParameters("{expr: \"ip('255.255.255.255').isGlobalUnicast()\", expected: false}")
  @TestParameters("{expr: \"ip('0.0.0.0').isGlobalUnicast()\", expected: false}")
  @TestParameters("{expr: \"ip('127.0.0.1').isGlobalUnicast()\", expected: false}")
  @TestParameters("{expr: \"ip('224.0.0.1').isGlobalUnicast()\", expected: false}")
  @TestParameters("{expr: \"ip('169.254.0.1').isGlobalUnicast()\", expected: false}")
  @TestParameters("{expr: \"ip('2001:db8::abcd').isGlobalUnicast()\", expected: true}")
  @TestParameters("{expr: \"ip('ff00::1').isGlobalUnicast()\", expected: false}")
  @TestParameters("{expr: \"ip('::').isGlobalUnicast()\", expected: false}")
  @TestParameters("{expr: \"ip('::1').isGlobalUnicast()\", expected: false}")
  @TestParameters("{expr: \"ip('fe80::1').isGlobalUnicast()\", expected: false}")
  @TestParameters("{expr: \"ip('::ffff:ffff').isGlobalUnicast()\", expected: true}")
  @TestParameters("{expr: \"ip('ff02::1').isLinkLocalMulticast()\", expected: true}")
  @TestParameters("{expr: \"ip('ff12::1').isLinkLocalMulticast()\", expected: true}")
  @TestParameters("{expr: \"ip('ff05::1').isLinkLocalMulticast()\", expected: false}")
  @TestParameters("{expr: \"ip('fd00::1').isLinkLocalMulticast()\", expected: false}")
  @TestParameters("{expr: \"ip('224.0.0.1').isLinkLocalMulticast()\", expected: true}")
  @TestParameters("{expr: \"ip('224.0.1.1').isLinkLocalMulticast()\", expected: false}")
  @TestParameters("{expr: \"ip('224.1.0.1').isLinkLocalMulticast()\", expected: false}")
  @TestParameters("{expr: \"ip('169.254.169.254').isLinkLocalUnicast()\", expected: true}")
  @TestParameters("{expr: \"ip('192.168.0.1').isLinkLocalUnicast()\", expected: false}")
  @TestParameters("{expr: \"ip('169.255.0.1').isLinkLocalUnicast()\", expected: false}")
  @TestParameters("{expr: \"ip('fe80::1').isLinkLocalUnicast()\", expected: true}")
  @TestParameters("{expr: \"ip('fd80::1').isLinkLocalUnicast()\", expected: false}")
  @TestParameters("{expr: \"ip('fec0::1').isLinkLocalUnicast()\", expected: false}")
  @TestParameters("{expr: \"ip('127.0.0.1').isLoopback()\", expected: true}")
  @TestParameters("{expr: \"ip('1.2.3.4').isLoopback()\", expected: false}")
  @TestParameters("{expr: \"ip('::1').isLoopback()\", expected: true}")
  @TestParameters("{expr: \"ip('2001:db8::abcd').isLoopback()\", expected: false}")
  @TestParameters("{expr: \"ip('0.0.0.0').isUnspecified()\", expected: true}")
  @TestParameters("{expr: \"ip('127.0.0.1').isUnspecified()\", expected: false}")
  @TestParameters("{expr: \"ip('::').isUnspecified()\", expected: true}")
  @TestParameters("{expr: \"ip('::1').isUnspecified()\", expected: false}")
  public void ipPredicates_evaluatesExpected(String expr, boolean expected) throws Exception {
    assertThat(eval(expr)).isEqualTo(expected);
  }

  @Test
  @TestParameters("{expr: \"isIP('1.2.3.4')\", expected: true}")
  @TestParameters("{expr: \"isIP('2001:db8::1')\", expected: true}")
  @TestParameters("{expr: \"isIP('64:ff9b::192.0.2.1')\", expected: true}")
  @TestParameters("{expr: \"isIP('::192.168.0.1')\", expected: true}")
  @TestParameters(
      "{expr: \"isIP('ffff:ffff:ffff:ffff:ffff:ffff:255.255.255.255')\", expected: true}")
  @TestParameters("{expr: \"isIP('')\", expected: false}")
  @TestParameters("{expr: \"isIP('not.an.ip')\", expected: false}")
  @TestParameters("{expr: \"isIP('127.0.0.1:80')\", expected: false}")
  @TestParameters("{expr: \"isIP('01.2.3.4')\", expected: false}")
  @TestParameters("{expr: \"isIP('192.168.001.1')\", expected: false}")
  @TestParameters("{expr: \"isIP('192.168.300.1')\", expected: false}")
  @TestParameters("{expr: \"isIP('192.168.0.1.0')\", expected: false}")
  @TestParameters("{expr: \"isIP('192.168.0.')\", expected: false}")
  @TestParameters("{expr: \"isIP('.192.168.0.1')\", expected: false}")
  @TestParameters("{expr: \"isIP('1.2.3')\", expected: false}")
  @TestParameters("{expr: \"isIP('1..2.3.4')\", expected: false}")
  @TestParameters("{expr: \"isIP(':')\", expected: false}")
  @TestParameters("{expr: \"isIP('fe801::1')\", expected: false}")
  @TestParameters("{expr: \"isIP('gggg::1')\", expected: false}")
  @TestParameters("{expr: \"isIP('gggg::1%en0')\", expected: false}")
  @TestParameters("{expr: \"isIP('fe80::1%')\", expected: false}")
  @TestParameters("{expr: \"isIP('%eth0')\", expected: false}")
  @TestParameters("{expr: \"isIP('::%eth0')\", expected: false}")
  @TestParameters("{expr: \"isIP('::1%eth0')\", expected: false}")
  @TestParameters("{expr: \"isIP('2001:db8::1.2.3.4%eth0')\", expected: false}")
  @TestParameters("{expr: \"isIP('2001:db8:::68')\", expected: false}")
  @TestParameters("{expr: \"isIP('1::2::3')\", expected: false}")
  @TestParameters("{expr: \"isIP('1:2:3:4:5:6:7::8')\", expected: false}")
  @TestParameters("{expr: \"isIP('1:2:3:4:5:6:7:1.2.3.4')\", expected: false}")
  @TestParameters("{expr: \"isIP('1:2:3:4:5:6::1.2.3.4')\", expected: false}")
  @TestParameters("{expr: \"isIP('1:2:3:4:5:6:7:8:9')\", expected: false}")
  @TestParameters("{expr: \"isIP('1:2:3:4:5:6:7')\", expected: false}")
  @TestParameters("{expr: \"isIP('1:2:3:4:5:192.168.0.1')\", expected: false}")
  @TestParameters("{expr: \"isIP('fe80::1%en0')\", expected: false}")
  @TestParameters("{expr: \"isIP('::ffff:192.168.0.1')\", expected: false}")
  @TestParameters("{expr: \"isIP('::ffff:c0a8:1')\", expected: false}")
  public void isIp_evaluatesExpected(String expr, boolean expected) throws Exception {
    assertThat(eval(expr)).isEqualTo(expected);
  }

  @Test
  @TestParameters("{expr: \"isCIDR('10.0.0.0/8')\", expected: true}")
  @TestParameters("{expr: \"isCIDR('10.0.0.1/8')\", expected: true}")
  @TestParameters("{expr: \"isCIDR('2001:db8::/32')\", expected: true}")
  @TestParameters("{expr: \"isCIDR('::/0')\", expected: true}")
  @TestParameters(
      "{expr: \"isCIDR('2001:0db8:1234:5678:9abc:def0:192.168.100.200/128')\", expected: true}")
  @TestParameters("{expr: \"isCIDR('10.0.0.0/999')\", expected: false}")
  @TestParameters("{expr: \"isCIDR('10.0.0.0/08')\", expected: false}")
  @TestParameters("{expr: \"isCIDR('10.0.0.0/00')\", expected: false}")
  @TestParameters("{expr: \"isCIDR('10.0.0.0/-1')\", expected: false}")
  @TestParameters("{expr: \"isCIDR('10.0.0.0/')\", expected: false}")
  @TestParameters("{expr: \"isCIDR('10.0.0.0')\", expected: false}")
  @TestParameters("{expr: \"isCIDR('10.0.0.0/33')\", expected: false}")
  @TestParameters("{expr: \"isCIDR('::/129')\", expected: false}")
  @TestParameters("{expr: \"isCIDR('fe80::1%en0/24')\", expected: false}")
  @TestParameters("{expr: \"isCIDR('::ffff:192.168.0.1/24')\", expected: false}")
  @TestParameters("{expr: \"isCIDR('999.0.0.1/24')\", expected: false}")
  @TestParameters("{expr: \"isCIDR('10.0.0.0/8/16')\", expected: false}")
  @TestParameters("{expr: \"isCIDR('10.0.0.0/1000')\", expected: false}")
  @TestParameters("{expr: \"isCIDR('fe80::1/64%en0')\", expected: false}")
  @TestParameters("{expr: \"isCIDR('10.0.0.0/ab')\", expected: false}")
  public void isCidr_evaluatesExpected(String expr, boolean expected) throws Exception {
    assertThat(eval(expr)).isEqualTo(expected);
  }

  @Test
  @TestParameters("{expr: \"cidr('10.0.0.0/8').containsCIDR(cidr('10.0.0.0/8'))\", expected: true}")
  @TestParameters(
      "{expr: \"cidr('10.0.0.0/8').containsCIDR(cidr('10.1.0.0/16'))\", expected: true}")
  @TestParameters("{expr: \"cidr('10.0.0.0/8').containsCIDR('10.1.0.0/16')\", expected: true}")
  @TestParameters(
      "{expr: \"cidr('192.168.0.0/24').containsCIDR('192.168.0.5/24')\", expected: true}")
  @TestParameters("{expr: \"cidr('10.0.0.0/8').containsCIDR(cidr('::1/128'))\", expected: false}")
  @TestParameters(
      "{expr: \"cidr('10.0.0.0/8').containsCIDR(cidr('11.0.0.0/8'))\", expected: false}")
  @TestParameters("{expr: \"cidr('10.0.0.0/8').containsCIDR(cidr('0.0.0.0/4'))\", expected: false}")
  @TestParameters(
      "{expr: \"cidr('2001:db8::/32').containsCIDR(cidr('2001:db8::/33'))\", expected: true}")
  @TestParameters(
      "{expr: \"cidr('2001:db8::/32').containsCIDR(cidr('2001:db8::/31'))\", expected: false}")
  @TestParameters("{expr: \"cidr('2001:db8::/32').containsCIDR('2001:db8::/33')\", expected: true}")
  @TestParameters(
      "{expr: \"cidr('2001:db8::/32').containsCIDR('2001:db8::/31')\", expected: false}")
  @TestParameters("{expr: \"cidr('10.0.0.0/8').containsIP(ip('10.255.255.255'))\", expected: true}")
  @TestParameters("{expr: \"cidr('10.0.0.0/8').containsIP(ip('10.0.0.0'))\", expected: true}")
  @TestParameters("{expr: \"cidr('10.0.0.0/8').containsIP(ip('10.1.2.3'))\", expected: true}")
  @TestParameters("{expr: \"cidr('10.0.0.0/8').containsIP('10.1.2.3')\", expected: true}")
  @TestParameters("{expr: \"cidr('192.168.1.5/24').containsIP('192.168.1.200')\", expected: true}")
  @TestParameters("{expr: \"cidr('10.0.0.0/8').containsIP(ip('11.0.0.0'))\", expected: false}")
  @TestParameters(
      "{expr: \"cidr('2001:db8::/32').containsIP(ip('192.168.1.1'))\", expected: false}")
  @TestParameters(
      "{expr: \"cidr('192.168.1.1/32').containsIP(ip('2001:db8::1'))\", expected: false}")
  @TestParameters("{expr: \"cidr('2001:db8::/32').containsIP(ip('2001:db8::1'))\", expected: true}")
  @TestParameters(
      "{expr: \"cidr('2001:db8::/32').containsIP(ip('2001:dc8::1'))\", expected: false}")
  @TestParameters("{expr: \"cidr('2001:db8::/32').containsIP('2001:db8::1')\", expected: true}")
  @TestParameters("{expr: \"cidr('2001:db8::/32').containsIP('2001:dc8::1')\", expected: false}")
  @TestParameters("{expr: \"cidr('2001:db8::/96').containsIP('2001:db8::1')\", expected: true}")
  @TestParameters("{expr: \"cidr('0.0.0.0/0').containsIP('192.168.1.1')\", expected: true}")
  @TestParameters("{expr: \"cidr('0.0.0.0/0').containsIP('::1')\", expected: false}")
  @TestParameters("{expr: \"cidr('::/0').containsIP('2001:db8::1')\", expected: true}")
  @TestParameters("{expr: \"cidr('::/0').containsIP('1.2.3.4')\", expected: false}")
  @TestParameters("{expr: \"cidr('192.168.1.5/32').containsIP('192.168.1.5')\", expected: true}")
  @TestParameters("{expr: \"cidr('192.168.1.5/32').containsIP('192.168.1.6')\", expected: false}")
  @TestParameters("{expr: \"cidr('2001:db8::1/128').containsIP('2001:db8::1')\", expected: true}")
  @TestParameters("{expr: \"cidr('2001:db8::1/128').containsIP('2001:db8::2')\", expected: false}")
  @TestParameters("{expr: \"cidr('0.0.0.0/0').containsCIDR('192.168.1.5/32')\", expected: true}")
  @TestParameters("{expr: \"cidr('::/0').containsCIDR('::1/128')\", expected: true}")
  public void cidrContainment_evaluatesExpected(String expr, boolean expected) throws Exception {
    assertThat(eval(expr)).isEqualTo(expected);
  }

  @Test
  @TestParameters("{expr: \"cidr('192.168.0.0/24').ip() == ip('192.168.0.0')\", expected: true}")
  @TestParameters("{expr: \"cidr('192.168.1.5/24').ip() == ip('192.168.1.5')\", expected: true}")
  @TestParameters("{expr: \"cidr('2001:db8::/32').ip() == ip('2001:db8::')\", expected: true}")
  @TestParameters(
      "{expr: \"cidr('192.168.1.5/24').masked() == cidr('192.168.1.0/24')\", expected: true}")
  @TestParameters(
      "{expr: \"cidr('192.168.1.0/24').masked() == cidr('192.168.1.0/24')\", expected: true}")
  @TestParameters("{expr: \"cidr('192.168.1.5/24') != cidr('192.168.1.0/24')\", expected: true}")
  @TestParameters("{expr: \"cidr('0.0.0.0/0').masked() == cidr('0.0.0.0/0')\", expected: true}")
  @TestParameters(
      "{expr: \"cidr('255.255.255.255/0').masked() == cidr('0.0.0.0/0')\", expected: true}")
  @TestParameters(
      "{expr: \"cidr('192.168.1.5/32').masked() == cidr('192.168.1.5/32')\", expected: true}")
  @TestParameters(
      "{expr: \"cidr('2001:db8::/32').masked() == cidr('2001:db8::/32')\", expected: true}")
  @TestParameters(
      "{expr: \"cidr('2001:db8:1::/32').masked() == cidr('2001:db8::/32')\", expected: true}")
  @TestParameters(
      "{expr: \"cidr('ffff:ffff:ffff:ffff:ffff:ffff:ffff:ffff/64').masked() =="
          + " cidr('ffff:ffff:ffff:ffff::/64')\", expected: true}")
  @TestParameters("{expr: \"cidr('ffff:ffff::/0').masked() == cidr('::/0')\", expected: true}")
  @TestParameters(
      "{expr: \"cidr('2001:db8::1/128').masked() == cidr('2001:db8::1/128')\", expected: true}")
  @TestParameters(
      "{expr: \"cidr('2001:db8::dead:beef/112').masked() == cidr('2001:db8::dead:0/112')\","
          + " expected: true}")
  @TestParameters("{expr: \"cidr('10.0.0.0/8').isMask()\", expected: true}")
  @TestParameters("{expr: \"cidr('10.0.0.1/8').isMask()\", expected: false}")
  @TestParameters("{expr: \"cidr('2001:db8::/32').isMask()\", expected: true}")
  @TestParameters("{expr: \"cidr('2001:db8::1/32').isMask()\", expected: false}")
  @TestParameters("{expr: \"cidr('0.0.0.0/0') != cidr('::/0')\", expected: true}")
  @TestParameters("{expr: \"dyn(ip('10.0.0.1')) != dyn(cidr('10.0.0.1/32'))\", expected: true}")
  @TestParameters("{expr: \"dyn(cidr('0.0.0.0/0')) != dyn(cidr('::/0'))\", expected: true}")
  @TestParameters("{expr: \"type(dyn(cidr('10.0.0.0/8'))) == net.CIDR\", expected: true}")
  @TestParameters("{expr: \"type(cidr('192.168.0.0/24')) == net.CIDR\", expected: true}")
  @TestParameters("{expr: \"type(ip('::1')) != net.CIDR\", expected: true}")
  @TestParameters("{expr: \"net.IP != net.CIDR\", expected: true}")
  public void cidrMaskingAndEquality_evaluatesExpected(String expr, boolean expected)
      throws Exception {
    assertThat(eval(expr)).isEqualTo(expected);
  }

  @Test
  @TestParameters("{expr: \"string(ip('1.2.3.4'))\", expected: '1.2.3.4'}")
  @TestParameters("{expr: \"string(dyn(ip('1.2.3.4')))\", expected: '1.2.3.4'}")
  @TestParameters("{expr: \"string(42) + ' ' + string(ip('1.2.3.4'))\", expected: '42 1.2.3.4'}")
  @TestParameters("{expr: \"string(ip('2001:db8::1'))\", expected: '2001:db8::1'}")
  @TestParameters("{expr: \"string(ip('2001:0DB8:0:0:0:0:0:1'))\", expected: '2001:db8::1'}")
  @TestParameters("{expr: \"string(ip('2001:0:0:1:0:0:0:1'))\", expected: '2001:0:0:1::1'}")
  @TestParameters("{expr: \"string(ip('2001:0:0:1:1:0:0:1'))\", expected: '2001::1:1:0:0:1'}")
  @TestParameters(
      "{expr: \"string(ip('2001:db8:0:1:1:1:1:1'))\", expected: '2001:db8:0:1:1:1:1:1'}")
  @TestParameters("{expr: \"string(ip('64:ff9b::192.0.2.1'))\", expected: '64:ff9b::c000:201'}")
  @TestParameters("{expr: \"string(ip('0:0:0:0:0:0:0:0'))\", expected: '::'}")
  @TestParameters(
      "{expr: \"string(ip('ffff:ffff:ffff:ffff:ffff:ffff:255.255.255.255'))\","
          + " expected: 'ffff:ffff:ffff:ffff:ffff:ffff:ffff:ffff'}")
  @TestParameters("{expr: \"string(cidr('10.0.0.0/8'))\", expected: '10.0.0.0/8'}")
  @TestParameters("{expr: \"string(cidr('192.168.1.5/24'))\", expected: '192.168.1.5/24'}")
  @TestParameters("{expr: \"string(cidr('::1/128'))\", expected: '::1/128'}")
  @TestParameters("{expr: \"string(cidr('2001:0DB8:0:0::1/64'))\", expected: '2001:db8::1/64'}")
  @TestParameters(
      "{expr: \"string(cidr('2001:0db8:1234:5678:9abc:def0:192.168.100.200/128'))\","
          + " expected: '2001:db8:1234:5678:9abc:def0:c0a8:64c8/128'}")
  public void stringConversion_success(String expr, String expected) throws Exception {
    assertThat(eval(expr)).isEqualTo(expected);
  }

  @Test
  @TestParameters("{expr: \"ip('127.0.0.1').family()\", expected: 4}")
  @TestParameters("{expr: \"ip('::1').family()\", expected: 6}")
  @TestParameters("{expr: \"cidr('0.0.0.0/0').prefixLength()\", expected: 0}")
  @TestParameters("{expr: \"cidr('192.168.0.0/24').prefixLength()\", expected: 24}")
  @TestParameters("{expr: \"cidr('192.168.1.5/32').prefixLength()\", expected: 32}")
  @TestParameters("{expr: \"cidr('::/0').prefixLength()\", expected: 0}")
  @TestParameters("{expr: \"cidr('2001:db8::/32').prefixLength()\", expected: 32}")
  @TestParameters("{expr: \"cidr('::1/128').prefixLength()\", expected: 128}")
  public void intReturnFunctions_success(String expr, long expected) throws Exception {
    assertThat(eval(expr)).isEqualTo(expected);
  }

  @Test
  @TestParameters("{expr: \"ip('192.168.0.1.0')\", errSubstr: 'IPv4 address too long'}")
  @TestParameters("{expr: \"ip('01.2.3.4')\", errSubstr: 'IPv4 field has octet with leading zero'}")
  @TestParameters("{expr: \"ip('999.999.999.999')\", errSubstr: 'IPv4 field has value >255'}")
  @TestParameters("{expr: \"ip('2001:db8:::68')\", errSubstr: 'multiple :: in IPv6 address'}")
  @TestParameters("{expr: \"ip('2001:db8:')\", errSubstr: 'trailing colon'}")
  @TestParameters(
      "{expr: \"ip(':2001:db8::1')\", errSubstr: 'each colon-separated field must have a digit'}")
  @TestParameters("{expr: \"ip('192.168.0.1%eth0')\", errSubstr: 'unexpected character'}")
  @TestParameters("{expr: \"ip('%eth0')\", errSubstr: 'missing IPv6 address'}")
  @TestParameters("{expr: \"ip('::%eth0')\", errSubstr: 'with zone value is not allowed'}")
  @TestParameters("{expr: \"ip('fe80::1%')\", errSubstr: 'with zone value is not allowed'}")
  @TestParameters("{expr: \"ip('fe80::1%en0')\", errSubstr: 'with zone value is not allowed'}")
  @TestParameters("{expr: \"ip('2001:db8::1.2.3.4%eth0')\", errSubstr: 'unexpected character'}")
  @TestParameters("{expr: \"ip('::ffff:192.168.0.1')\", errSubstr: 'IPv4-mapped IPv6 address'}")
  @TestParameters("{expr: \"ip('::ffff:c0a8:1')\", errSubstr: 'IPv4-mapped IPv6 address'}")
  @TestParameters("{expr: \"ip('::FFFF:192.168.0.1')\", errSubstr: 'IPv4-mapped IPv6 address'}")
  @TestParameters("{expr: \"ip.isCanonical('127.0.0.1.0')\", errSubstr: 'IPv4 address too long'}")
  @TestParameters(
      "{expr: \"ip.isCanonical('2001:db8:::68')\", errSubstr: 'multiple :: in IPv6 address'}")
  @TestParameters(
      "{expr: \"ip.isCanonical('fe80::1%en0')\", errSubstr: 'with zone value is not allowed'}")
  @TestParameters("{expr: \"cidr('192.168.0.0/')\", errSubstr: 'empty prefix'}")
  @TestParameters("{expr: \"cidr('10.0.0.0/08')\", errSubstr: 'prefix length has leading zero'}")
  @TestParameters("{expr: \"cidr('10.0.0.0/999')\", errSubstr: 'prefix length out of range'}")
  @TestParameters("{expr: \"cidr('fe80::1%en0/24')\", errSubstr: 'with zone value is not allowed'}")
  @TestParameters(
      "{expr: \"cidr('::ffff:192.168.0.1/24')\", errSubstr: 'IPv4-mapped IPv6 address'}")
  @TestParameters(
      "{expr: \"cidr('10.0.0.0/8').containsIP('not-an-ip')\", errSubstr: 'unable to parse IP'}")
  @TestParameters(
      "{expr: \"cidr('10.0.0.0/8').containsCIDR('not-a-cidr')\", errSubstr: \"no '/'\"}")
  @TestParameters("{expr: \"cidr('2001:db8::/')\", errSubstr: 'empty prefix'}")
  @TestParameters("{expr: \"cidr('1.2.3.4')\", errSubstr: \"no '/'\"}")
  @TestParameters("{expr: \"cidr('not-an-ip/24')\", errSubstr: 'unable to parse IP'}")
  @TestParameters("{expr: \"cidr('10.0.0.0/1000')\", errSubstr: 'prefix length out of range'}")
  @TestParameters("{expr: \"cidr('10.0.0.0/2a')\", errSubstr: 'invalid prefix length'}")
  @TestParameters("{expr: \"cidr('10.0.0.0/8/16')\", errSubstr: 'unexpected character'}")
  @TestParameters("{expr: \"cidr('fe80::1/64%en0')\", errSubstr: 'invalid prefix length'}")
  public void runtimeErrors_throwsEvaluationException(String expr, String errSubstr) {
    CelEvaluationException thrown = assertThrows(CelEvaluationException.class, () -> eval(expr));

    assertThat(thrown.getErrorCode()).isEqualTo(CelErrorCode.BAD_FORMAT);
    assertThat(thrown).hasMessageThat().contains(errSubstr);
    assertThat(thrown).hasCauseThat().isInstanceOf(CelBadFormatException.class);
  }

  @Test
  @TestParameters("{fn: 'isIP'}")
  @TestParameters("{fn: 'isCIDR'}")
  public void oversizedInput_validationPredicateReturnsFalse(String fn) throws Exception {
    assertThat(eval(fn + "('" + Strings.repeat("a", 1000) + "')")).isEqualTo(false);
  }

  @Test
  @TestParameters(
      "{exprTemplate: \"ip('%s')\", expectedPrefix: \"IP Address '\", truncatedLength: 45,"
          + " expectedError: 'address too long'}")
  @TestParameters(
      "{exprTemplate: \"ip.isCanonical('%s')\", expectedPrefix: \"IP Address '\","
          + " truncatedLength: 45, expectedError: 'address too long'}")
  @TestParameters(
      "{exprTemplate: \"cidr('10.0.0.0/8').containsIP('%s')\", expectedPrefix: \"IP Address '\","
          + " truncatedLength: 45, expectedError: 'address too long'}")
  @TestParameters(
      "{exprTemplate: \"cidr('%s')\", expectedPrefix: \"CIDR '\", truncatedLength: 49,"
          + " expectedError: 'CIDR too long'}")
  @TestParameters(
      "{exprTemplate: \"cidr('10.0.0.0/8').containsCIDR('%s')\", expectedPrefix: \"CIDR '\","
          + " truncatedLength: 49, expectedError: 'CIDR too long'}")
  public void oversizedInput_throwsTruncatedBadFormatException(
      String exprTemplate, String expectedPrefix, int truncatedLength, String expectedError) {
    String oversized = Strings.repeat("a", 1000);
    String expr = String.format(exprTemplate, oversized);

    CelEvaluationException thrown = assertThrows(CelEvaluationException.class, () -> eval(expr));

    assertThat(thrown.getErrorCode()).isEqualTo(CelErrorCode.BAD_FORMAT);
    assertThat(thrown).hasCauseThat().isInstanceOf(CelBadFormatException.class);
    assertThat(thrown)
        .hasMessageThat()
        .contains(expectedPrefix + Strings.repeat("a", truncatedLength) + "...");
    assertThat(thrown).hasMessageThat().contains(expectedError);
    assertThat(thrown).hasMessageThat().doesNotContain(oversized);
  }

  @Test
  @TestParameters(
      "{expr: \"{dyn(ip('1.2.3.4')): 1}\", expectedType: 'net.IP',"
          + " forbiddenClass: 'dev.cel.extensions.CelIpAddress'}")
  @TestParameters(
      "{expr: \"{dyn(cidr('10.0.0.0/8')): 1}\", expectedType: 'net.CIDR',"
          + " forbiddenClass: 'dev.cel.extensions.CelCidr'}")
  public void runtimeErrors_opaqueMapKey_reportsCelTypeName(
      String expr, String expectedType, String forbiddenClass) {
    CelEvaluationException mapKeyError =
        assertThrows(CelEvaluationException.class, () -> eval(expr));

    assertThat(mapKeyError).hasMessageThat().contains("Unsupported key type: " + expectedType);
    assertThat(mapKeyError).hasMessageThat().doesNotContain(forbiddenClass);
  }

  @Test
  @TestParameters(
      "{expr: \"'%s'.format([ip('1.2.3.4')])\", expectedType: 'net.IP',"
          + " forbiddenClass: 'dev.cel.extensions.CelIpAddress'}")
  @TestParameters(
      "{expr: \"'%s'.format([cidr('10.0.0.0/8')])\", expectedType: 'net.CIDR',"
          + " forbiddenClass: 'dev.cel.extensions.CelCidr'}")
  public void runtimeErrors_stringFormat_reportsCelTypeName(
      String expr, String expectedType, String forbiddenClass) {
    Cel celWithStrings =
        CelFactory.plannerCelBuilder()
            .addCompilerLibraries(CelExtensions.network(), CelExtensions.strings())
            .addRuntimeLibraries(CelExtensions.network(), CelExtensions.strings())
            .build();

    CelEvaluationException formatError =
        assertThrows(CelEvaluationException.class, () -> eval(celWithStrings, expr));

    assertThat(formatError).hasMessageThat().contains(expectedType);
    assertThat(formatError).hasMessageThat().doesNotContain(forbiddenClass);
  }

  @Test
  @TestParameters(
      "{expr: 'ip(123)', expectedMsg: \"found no matching overload for 'ip' applied to '(int)'\"}")
  @TestParameters(
      "{expr: \"isIP(cidr('192.168.0.0/24'))\","
          + " expectedMsg: \"found no matching overload for 'isIP' applied to '(net.CIDR)'\"}")
  public void compileErrors_invalidTypes_throwsValidationException(
      String expr, String expectedMsg) {
    Assume.assumeFalse(isParseOnly);

    CelValidationException thrown =
        assertThrows(CelValidationException.class, () -> cel.compile(expr).getAst());

    assertThat(thrown).hasMessageThat().contains(expectedMsg);
  }

  @Test
  public void boundOpaqueVariables_andDirectOpaqueReturn_success(
      @TestParameter BoundOpaqueTestCase testCase) throws Exception {
    Cel customCel =
        CelFactory.plannerCelBuilder()
            .addCompilerLibraries(CelExtensions.network())
            .addRuntimeLibraries(CelExtensions.network())
            .addVar("addr", CelIpAddress.IP_TYPE)
            .addVar("subnet", CelCidr.CIDR_TYPE)
            .build();
    ImmutableMap<String, Object> vars =
        ImmutableMap.of(
            "addr", CelIpAddress.parse("10.1.2.3"),
            "subnet", CelCidr.parse("10.0.0.0/8"));

    assertThat(eval(customCel, testCase.expr, vars)).isEqualTo(testCase.expected());
  }

  @Test
  public void separateLibraryAndLiteRuntime_checkedAndParseOnly_success(
      @TestParameter LiteRuntimeExprTestCase testCase) throws Exception {
    CelCompiler compiler =
        CelCompilerFactory.standardCelCompilerBuilder()
            .addLibraries(CelNetworkCompilerLibrary.network())
            .build();
    CelLiteRuntime liteRuntime =
        CelLiteRuntimeFactory.newLiteRuntimeBuilder()
            .setStandardFunctions(CelStandardFunctions.ALL_STANDARD_FUNCTIONS)
            .addLibraries(CelNetworkRuntimeLibrary.network())
            .build();
    CelAbstractSyntaxTree ast =
        isParseOnly
            ? compiler.parse(testCase.expr).getAst()
            : compiler.compile(testCase.expr).getAst();

    assertThat(liteRuntime.createProgram(ast).eval()).isEqualTo(testCase.expected());
  }

  @Test
  @TestParameters("{version: 0}")
  @TestParameters("{version: 1}")
  @TestParameters("{version: 2147483647}")
  public void separateLibraryAndPlanner_supportedVersions_success(int version) throws Exception {
    CelCompiler compiler =
        CelCompilerFactory.standardCelCompilerBuilder()
            .addLibraries(CelNetworkCompilerLibrary.network(version))
            .build();
    CelNetworkRuntimeLibrary runtimeLibrary = CelNetworkRuntimeLibrary.network(version);
    CelRuntime runtime =
        CelRuntimeFactory.plannerRuntimeBuilder()
            .addTypeProvider(CelNetworkTypeProvider.INSTANCE)
            .addFunctionBindings(runtimeLibrary.newFunctionBindings())
            .build();
    CelAbstractSyntaxTree ast =
        compiler.compile("cidr('192.168.1.5/24').masked().isMask()").getAst();

    Object result = runtime.createProgram(ast).eval();

    assertThat(result).isEqualTo(true);
  }

  @Test
  @TestParameters("{version: 0}")
  @TestParameters("{version: 1}")
  @TestParameters("{version: 2147483647}")
  public void separateLibraryAndLite_supportedVersions_success(int version) throws Exception {
    CelCompiler compiler =
        CelCompilerFactory.standardCelCompilerBuilder()
            .addLibraries(CelNetworkCompilerLibrary.network(version))
            .build();
    CelLiteRuntime liteRuntime =
        CelLiteRuntimeFactory.newLiteRuntimeBuilder()
            .addLibraries(CelNetworkRuntimeLibrary.network(version))
            .build();
    CelAbstractSyntaxTree ast = compiler.compile("isIP('::1')").getAst();

    Object result = liteRuntime.createProgram(ast).eval();

    assertThat(result).isEqualTo(true);
  }

  @Test
  public void separateLibraryAndRuntime_varargsFunctionSubset_evaluatesSelected() throws Exception {
    CelCompiler compiler =
        CelCompilerFactory.standardCelCompilerBuilder()
            .addLibraries(
                CelNetworkCompilerLibrary.network(CelNetworkCompilerLibrary.Function.IS_IP))
            .build();
    CelNetworkRuntimeLibrary runtimeLibrary =
        CelNetworkRuntimeLibrary.network(CelNetworkRuntimeLibrary.Function.IS_IP);
    CelRuntime runtime =
        CelRuntimeFactory.plannerRuntimeBuilder()
            .addTypeProvider(CelNetworkTypeProvider.INSTANCE)
            .addFunctionBindings(runtimeLibrary.newFunctionBindings())
            .build();
    CelAbstractSyntaxTree ast = compiler.compile("isIP('127.0.0.1')").getAst();

    Object result = runtime.createProgram(ast).eval();

    assertThat(result).isEqualTo(true);
  }

  @Test
  public void separateLibrary_varargsFunctionSubset_rejectsUnselectedFunction() {
    CelCompiler compiler =
        CelCompilerFactory.standardCelCompilerBuilder()
            .addLibraries(
                CelNetworkCompilerLibrary.network(CelNetworkCompilerLibrary.Function.IS_IP))
            .build();

    CelValidationException undeclaredError =
        assertThrows(
            CelValidationException.class, () -> compiler.compile("isCIDR('10.0.0.0/8')").getAst());

    assertThat(undeclaredError).hasMessageThat().contains("undeclared reference to 'isCIDR'");
  }

  @Test
  public void separateLibraryAndLiteRuntime_setFunctionSubset_evaluatesSelected() throws Exception {
    CelNetworkCompilerLibrary compilerLibrary =
        CelNetworkCompilerLibrary.network(
            ImmutableSet.of(CelNetworkCompilerLibrary.Function.IS_IP));
    CelCompiler setCompiler =
        CelCompilerFactory.standardCelCompilerBuilder().addLibraries(compilerLibrary).build();
    CelLiteRuntime setLiteRuntime =
        CelLiteRuntimeFactory.newLiteRuntimeBuilder()
            .addLibraries(
                CelNetworkRuntimeLibrary.network(
                    ImmutableSet.of(CelNetworkRuntimeLibrary.Function.IS_IP)))
            .build();
    CelAbstractSyntaxTree ast = setCompiler.compile("isIP('127.0.0.1')").getAst();

    Object result = setLiteRuntime.createProgram(ast).eval();

    assertThat(compilerLibrary.version()).isEqualTo(-1);
    assertThat(result).isEqualTo(true);
  }

  @Test
  public void emptyFunctionSubset_compilerLibrary_declaresNoFunctions() {
    CelNetworkCompilerLibrary compilerLibrary =
        CelNetworkCompilerLibrary.network(ImmutableSet.of());
    CelCompiler compiler =
        CelCompilerFactory.standardCelCompilerBuilder().addLibraries(compilerLibrary).build();

    CelValidationException thrown =
        assertThrows(
            CelValidationException.class, () -> compiler.compile("isIP('127.0.0.1')").getAst());

    assertThat(compilerLibrary.functions()).isEmpty();
    assertThat(thrown).hasMessageThat().contains("undeclared reference to 'isIP'");
  }

  @Test
  public void emptyFunctionSubset_runtimeLibrary_bindsNoFunctions() {
    CelNetworkRuntimeLibrary runtimeLibrary = CelNetworkRuntimeLibrary.network(ImmutableSet.of());

    assertThat(runtimeLibrary.newFunctionBindings()).isEmpty();
  }

  @Test
  public void network_subsetOfFunctions_evaluatesSelected() throws Exception {
    CelNetworkExtensions subsetExtension =
        CelExtensions.network(
            CelNetworkExtensions.Function.IP, CelNetworkExtensions.Function.STRING);
    Cel subsetCel =
        CelFactory.plannerCelBuilder()
            .addCompilerLibraries(subsetExtension)
            .addRuntimeLibraries(subsetExtension)
            .build();

    Object result = eval(subsetCel, "string(ip('127.0.0.1'))");

    assertThat(result).isEqualTo("127.0.0.1");
  }

  @Test
  public void network_subsetOfFunctions_rejectsUnselected() {
    CelNetworkExtensions subsetExtension =
        CelExtensions.network(
            CelNetworkExtensions.Function.IP, CelNetworkExtensions.Function.STRING);
    Cel subsetCel =
        CelFactory.plannerCelBuilder()
            .addCompilerLibraries(subsetExtension)
            .addRuntimeLibraries(subsetExtension)
            .build();

    CelValidationException undeclaredError =
        assertThrows(
            CelValidationException.class,
            () -> subsetCel.compile("ip('127.0.0.1').family()").getAst());

    assertThat(undeclaredError).hasMessageThat().contains("undeclared reference to 'family'");
  }

  @Test
  public void network_setOfFunctions_success() throws Exception {
    CelNetworkExtensions setExtension =
        CelExtensions.network(ImmutableSet.of(CelNetworkExtensions.Function.IS_CIDR));
    Cel setCel =
        CelFactory.plannerCelBuilder()
            .addCompilerLibraries(setExtension)
            .addRuntimeLibraries(setExtension)
            .build();

    assertThat(setExtension.version()).isEqualTo(-1);
    assertThat(eval(setCel, "isCIDR('10.0.0.0/8')")).isEqualTo(true);
  }

  @Test
  @TestParameters("{version: 0}")
  @TestParameters("{version: 1}")
  @TestParameters("{version: 2147483647}")
  public void network_versioned_success(int version) throws Exception {
    CelNetworkExtensions versionedExtension = CelExtensions.network(version);
    Cel versionedCel =
        CelFactory.plannerCelBuilder()
            .addCompilerLibraries(versionedExtension)
            .addRuntimeLibraries(versionedExtension)
            .build();

    assertThat(eval(versionedCel, "isIP('::1')")).isEqualTo(true);
  }

  @Test
  @TestParameters("{version: -1}")
  @TestParameters("{version: 2}")
  @TestParameters("{version: 99}")
  public void unsupportedVersion_throws(int version) {
    IllegalArgumentException extensionsError =
        assertThrows(IllegalArgumentException.class, () -> CelExtensions.network(version));
    IllegalArgumentException compilerError =
        assertThrows(
            IllegalArgumentException.class, () -> CelNetworkCompilerLibrary.network(version));
    IllegalArgumentException runtimeError =
        assertThrows(
            IllegalArgumentException.class, () -> CelNetworkRuntimeLibrary.network(version));

    assertThat(extensionsError)
        .hasMessageThat()
        .contains("Unsupported 'network' extension version " + version);
    assertThat(compilerError)
        .hasMessageThat()
        .contains("Unsupported 'network' extension version " + version);
    assertThat(runtimeError)
        .hasMessageThat()
        .contains("Unsupported 'network' extension version " + version);
  }

  @Test
  public void network_defaultsToLatestVersion() {
    CelNetworkExtensions extensions = CelExtensions.network();
    assertThat(extensions).isSameInstanceAs(CelNetworkExtensions.library().latest());
    assertThat(extensions.version()).isEqualTo(1);
    assertThat(extensions.functions()).isEqualTo(CelNetworkCompilerLibrary.network().functions());
    assertThat(extensions.variables()).isEqualTo(CelNetworkCompilerLibrary.network().variables());
    assertThat(extensions.macros()).isEmpty();
  }

  @Test
  @SuppressWarnings("deprecation") // Testing unsupported legacy runtime behavior.
  public void network_legacyRuntime_throwsUnsupportedOperationException() throws Exception {
    CelRuntimeBuilder legacyRuntimeBuilder =
        CelRuntimeFactory.legacyCelRuntimeBuilder().addLibraries(CelExtensions.network());

    assertThrows(UnsupportedOperationException.class, legacyRuntimeBuilder::build);
    Cel legacyCel =
        CelFactory.legacyCelBuilder()
            .addCompilerLibraries(CelExtensions.network())
            .addRuntimeLibraries(CelExtensions.network())
            .build();
    CelAbstractSyntaxTree ast = legacyCel.compile("isIP('127.0.0.1')").getAst();

    assertThrows(UnsupportedOperationException.class, () -> legacyCel.createProgram(ast));
  }

  @Test
  public void nullArguments_throwNullPointerException(
      @TestParameter NullArgumentTestCase testCase) {
    assertThrows(NullPointerException.class, testCase::invoke);
  }

  private Object eval(String expr) throws CelException {
    return eval(cel, expr, ImmutableMap.of());
  }

  private Object eval(Cel cel, String expr) throws CelException {
    return eval(cel, expr, ImmutableMap.of());
  }

  private Object eval(Cel cel, String expr, Map<String, ?> variables) throws CelException {
    CelAbstractSyntaxTree ast = isParseOnly ? cel.parse(expr).getAst() : cel.compile(expr).getAst();
    return cel.createProgram(ast).eval(variables);
  }

  private enum BoundOpaqueTestCase {
    CONTAINS_IP_AND_TYPE("subnet.containsIP(addr) && type(addr) == net.IP") {
      @Override
      Object expected() {
        return true;
      }
    },
    IP_DIRECT_RETURN("ip('10.1.2.3')") {
      @Override
      Object expected() {
        return CelIpAddress.parse("10.1.2.3");
      }
    },
    CIDR_DIRECT_RETURN("cidr('10.0.0.0/8')") {
      @Override
      Object expected() {
        return CelCidr.parse("10.0.0.0/8");
      }
    },
    IP_TYPE_VALUE("net.IP") {
      @Override
      Object expected() {
        return TypeType.create(CelIpAddress.IP_TYPE);
      }
    },
    CIDR_TYPE_VALUE("net.CIDR") {
      @Override
      Object expected() {
        return TypeType.create(CelCidr.CIDR_TYPE);
      }
    };

    private final String expr;

    abstract Object expected();

    BoundOpaqueTestCase(String expr) {
      this.expr = expr;
    }
  }

  private enum LiteRuntimeExprTestCase {
    TYPE_AND_MASKED(
        "type(ip('192.168.0.1')) == net.IP && type(cidr('192.168.0.0/24')) == net.CIDR &&"
            + " string(cidr('10.0.0.1/8').masked()) == '10.0.0.0/8'") {
      @Override
      Object expected() {
        return true;
      }
    },
    STRING_CONVERSION("string(ip('2001:0DB8::1'))") {
      @Override
      Object expected() {
        return "2001:db8::1";
      }
    },
    DYNAMIC_STRING_DISPATCH("string(dyn(ip('1.2.3.4'))) + ' ' + string(42)") {
      @Override
      Object expected() {
        return "1.2.3.4 42";
      }
    };

    private final String expr;

    abstract Object expected();

    LiteRuntimeExprTestCase(String expr) {
      this.expr = expr;
    }
  }

  private enum NullArgumentTestCase {
    COMPILER_VARARGS {
      @Override
      void invoke() {
        CelNetworkCompilerLibrary.network((CelNetworkCompilerLibrary.Function[]) null);
      }
    },
    COMPILER_SET {
      @Override
      void invoke() {
        CelNetworkCompilerLibrary.network((Set<CelNetworkCompilerLibrary.Function>) null);
      }
    },
    COMPILER_SET_CHECKER_OPTIONS {
      @Override
      void invoke() {
        CelNetworkCompilerLibrary.network().setCheckerOptions(null);
      }
    },
    RUNTIME_VARARGS {
      @Override
      void invoke() {
        CelNetworkRuntimeLibrary.network((CelNetworkRuntimeLibrary.Function[]) null);
      }
    },
    RUNTIME_SET {
      @Override
      void invoke() {
        CelNetworkRuntimeLibrary.network((Set<CelNetworkRuntimeLibrary.Function>) null);
      }
    },
    RUNTIME_SET_RUNTIME_OPTIONS {
      @Override
      void invoke() {
        CelNetworkRuntimeLibrary.network().setRuntimeOptions(null);
      }
    },
    EXTENSIONS_VARARGS {
      @Override
      void invoke() {
        CelExtensions.network((CelNetworkExtensions.Function[]) null);
      }
    },
    EXTENSIONS_SET {
      @Override
      void invoke() {
        CelExtensions.network((Set<CelNetworkExtensions.Function>) null);
      }
    },
    EXTENSIONS_SET_CHECKER_OPTIONS {
      @Override
      void invoke() {
        CelExtensions.network().setCheckerOptions(null);
      }
    },
    EXTENSIONS_SET_RUNTIME_OPTIONS {
      @Override
      void invoke() {
        CelExtensions.network().setRuntimeOptions(null);
      }
    };

    abstract void invoke();
  }
}
