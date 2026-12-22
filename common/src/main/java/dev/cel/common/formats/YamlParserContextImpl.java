// Copyright 2024 Google LLC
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

package dev.cel.common.formats;

import static dev.cel.common.formats.YamlHelper.ERROR;
import static dev.cel.common.formats.YamlHelper.assertYamlType;

import com.google.common.base.CharMatcher;
import dev.cel.common.CelIssue;
import dev.cel.common.CelSourceHelper;
import dev.cel.common.CelSourceLocation;
import dev.cel.common.Source;
import dev.cel.common.annotations.Internal;
import dev.cel.common.formats.YamlHelper.YamlNodeType;
import dev.cel.common.internal.CelCodePointArray;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.yaml.snakeyaml.DumperOptions.ScalarStyle;
import org.yaml.snakeyaml.nodes.Node;
import org.yaml.snakeyaml.nodes.ScalarNode;

/**
 * Class to assist with storing generic configuration parsing context.
 *
 * <p>CEL Library Internals. Do not use.
 */
@Internal
public final class YamlParserContextImpl implements ParserContext<Node> {

  private static final CharMatcher SPACE_OR_LINE_BREAK = CharMatcher.anyOf(" \r\n");

  private final ArrayList<CelIssue> issues;
  private final HashMap<Long, CelSourceLocation> idToLocationMap;
  private final HashMap<Long, Integer> idToOffsetMap;
  private final Source policySource;
  private long id;

  @Override
  public void reportError(long id, String message) {
    issues.add(CelIssue.formatError(idToLocationMap.get(id), message));
  }

  @Override
  public List<CelIssue> getIssues() {
    return issues;
  }

  @Override
  public Map<Long, Integer> getIdToOffsetMap() {
    return idToOffsetMap;
  }

  @Override
  public ValueString newYamlString(Node node) {
    long id = collectMetadata(node);
    if (!assertYamlType(this, id, node, YamlNodeType.STRING, YamlNodeType.TEXT)) {
      return ValueString.of(id, ERROR);
    }

    ScalarNode scalarNode = (ScalarNode) node;
    return ValueString.of(id, scalarNode.getValue());
  }

  @Override
  public ValueString newSourceString(Node node) {
    long id = collectMetadata(node);
    if (!assertYamlType(this, id, node, YamlNodeType.STRING, YamlNodeType.TEXT)) {
      return ValueString.of(id, ERROR);
    }

    ScalarNode scalarNode = (ScalarNode) node;
    ScalarStyle style = scalarNode.getScalarStyle();
    if (style.equals(ScalarStyle.FOLDED) || style.equals(ScalarStyle.LITERAL)) {
      if (!hasLfOrCrlfLineBreaks(node)) {
        reportError(id, "Block scalar line breaks must be LF or CRLF");
        return ValueString.of(id, ERROR);
      }
      int contentOffset = idToOffsetMap.get(id);
      if (contentOffset == node.getStartMark().getIndex()) {
        return ValueString.of(id, "");
      }
      int startOffset = contentOffset - idToLocationMap.get(id).getColumn();
      idToOffsetMap.put(id, startOffset);

      return ValueString.of(
          id,
          SPACE_OR_LINE_BREAK.trimTrailingFrom(
              policySource.getContent().substring(startOffset, node.getEndMark().getIndex())));
    }

    return ValueString.of(id, scalarNode.getValue());
  }

  @Override
  public long collectMetadata(Node node) {
    long id = nextId();
    int offset = node.getStartMark().getIndex();
    if (node instanceof ScalarNode) {
      switch (((ScalarNode) node).getScalarStyle()) {
        case SINGLE_QUOTED:
        case DOUBLE_QUOTED:
          offset++;
          break;
        case LITERAL:
        case FOLDED:
          if (hasLfOrCrlfLineBreaks(node)) {
            offset = blockContentOffset(node);
          }
          break;
        default:
          break;
      }
    }
    idToLocationMap.put(id, toSourceLocation(offset));
    idToOffsetMap.put(id, offset);

    return id;
  }

  @Override
  public long nextId() {
    return ++id;
  }

  private CelSourceLocation toSourceLocation(int offset) {
    return CelSourceHelper.findOffsetLocation(policySource.getContent(), offset);
  }

  /** Returns the offset of a block scalar's first content character, or its start if empty. */
  private int blockContentOffset(Node node) {
    CelCodePointArray content = policySource.getContent();
    int start = node.getStartMark().getIndex();
    int end = node.getEndMark().getIndex();
    int i = start;
    for (int c = content.get(i); c != '|' && c != '>'; c = content.get(++i)) {
      if (c == '#') {
        while (content.get(i + 1) != '\n') {
          i++;
        }
      } else if (c == '!' || c == '&') {
        while (content.get(i + 1) > ' ') {
          i++;
        }
      }
    }
    while (i < end && content.get(i) != '\n') {
      i++;
    }
    while (i < end && " \r\n".indexOf(content.get(i)) != -1) {
      i++;
    }
    return i < end ? i : start;
  }

  /** YAML also breaks lines on bare CR, NEL, LS and PS, which the source does not. */
  private boolean hasLfOrCrlfLineBreaks(Node node) {
    return node.getEndMark().getLine() - node.getStartMark().getLine()
        == toSourceLocation(node.getEndMark().getIndex()).getLine()
            - toSourceLocation(node.getStartMark().getIndex()).getLine();
  }

  public static ParserContext<Node> newInstance(Source source) {
    return new YamlParserContextImpl(source);
  }

  private YamlParserContextImpl(Source source) {
    this.issues = new ArrayList<>();
    this.idToLocationMap = new HashMap<>();
    this.idToOffsetMap = new HashMap<>();
    this.policySource = source;
  }
}
