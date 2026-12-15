#!/usr/bin/env node
/**
 * 从官方插件仓库的 plugin.json.match 生成可提交的链接过滤清单。
 *
 * 默认读取：
 *   ../Mustard-Plugins/plugins/<id>/plugin.json
 *   tools/link_filter_overrides.json
 * 默认写出：
 *   app/src/main/assets/link_filters.json
 *
 * 这里只做离线生成；Gradle / CI 构建只读取已提交的 link_filters.json，不读取插件仓库、不联网。
 *
 * 支持的自动提取形态（保守子集）：
 *   1. 以 ^https?:// 开头（也支持 ^https:// / ^http://），后接主机表达式和字面量路径前缀；
 *   2. 主机表达式里的捕获/非捕获分组只做字面量并列展开，例如 (pan|drive)、weibo\.(com|cn)；
 *   3. 可选子域前缀 (www\.|m\.)? / (?:www\.)? 会展开为裸域 + 对应前缀；
 *   4. 可选或零次以上的单标签子域组 ([a-z0-9-]+\.)? / (?:[0-9a-z-]+\.)* 会映射为裸域 + *.基础域；
 *   5. 路径只能是字面量前缀，例如 /s/、/video/；含正则、查询串、字符类、重复量词等一律跳过并警告。
 *
 * 手工覆盖表按插件 id 提供完整 rules（存在时替代该插件的自动结果），支持：
 *   { "overrides": { "<id>": { "reason": "...", "rules": [
 *       { "schemes": ["https", "http"], "hosts": ["example.com", "*.example.com"], "pathPrefixes": ["/s/"] }
 *   ] } } }
 * schemes 省略时默认 ["https", "http"]。
 */
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const MUSTARD_ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const args = parseArgs(process.argv.slice(2));
const pluginsDir = path.resolve(args['plugins-dir'] || path.join(MUSTARD_ROOT, '..', 'Mustard-Plugins', 'plugins'));
const overridesFile = path.resolve(args.overrides || path.join(MUSTARD_ROOT, 'tools', 'link_filter_overrides.json'));
const outFile = path.resolve(args.out || path.join(MUSTARD_ROOT, 'app', 'src', 'main', 'assets', 'link_filters.json'));
const checkOnly = args.check === true;
const WILDCARD = '\u0001';

function parseArgs(argv) {
  const out = {};
  for (let i = 0; i < argv.length; i++) {
    const a = argv[i];
    if (!a.startsWith('--')) continue;
    const key = a.slice(2);
    if (key === 'check') out[key] = true;
    else out[key] = argv[++i];
  }
  return out;
}

function readJson(file) {
  return JSON.parse(fs.readFileSync(file, 'utf8'));
}

function findGroupEnd(src, start) {
  let depth = 0;
  let inClass = false;
  for (let i = start; i < src.length; i++) {
    const ch = src[i];
    if (ch === '\\') {
      i++;
      continue;
    }
    if (inClass) {
      if (ch === ']') inClass = false;
      continue;
    }
    if (ch === '[') {
      inClass = true;
      continue;
    }
    if (ch === '(') depth++;
    else if (ch === ')') {
      depth--;
      if (depth === 0) return i;
    }
  }
  throw new Error(`分组缺少右括号：${src}`);
}

function isWildcardLabelGroup(content) {
  const m = content.match(/^\[([a-z0-9-]+)\]\+(.*)$/);
  return !!m && m[2] === '\\.';
}

function validateHost(raw) {
  let host = raw.toLowerCase();
  if (host.includes(WILDCARD)) {
    const prefixMatches = host.match(/\u0001/g) || [];
    if (prefixMatches.length !== 1 || !host.startsWith(WILDCARD)) {
      throw new Error(`通配子域只能出现在主机名最左侧：${raw}`);
    }
    host = '*.' + host.slice(1);
  }
  if (!host || (host.includes('*') && !host.startsWith('*.'))) throw new Error(`非法主机：${raw}`);
  const base = host.startsWith('*.') ? host.slice(2) : host;
  if (base.length > 253 || base.includes('*')) throw new Error(`非法主机：${raw}`);
  const labels = base.split('.');
  if (labels.length < 2) throw new Error(`主机缺少顶级域：${raw}`);
  for (const label of labels) {
    if (!/^[a-z\d](?:[a-z\d-]{0,61}[a-z\d])?$/.test(label)) {
      throw new Error(`非法主机标签：${raw}`);
    }
  }
  return host;
}

function validateHostPatternInput(value) {
  if (typeof value !== 'string' || !value.trim()) throw new Error('主机过滤必须是非空字符串');
  return validateHost(value.trim());
}

function validatePathPrefix(value) {
  if (typeof value !== 'string' || !value.startsWith('/')) {
    throw new Error(`路径前缀必须以 / 开头：${value}`);
  }
  const allowed = "._~!$&'+,;=:@%/-";
  for (const ch of value.slice(1)) {
    if (!allowed.includes(ch) && !/[a-zA-Z\d]/.test(ch)) {
      throw new Error(`路径前缀含非字面量字符：${value}`);
    }
  }
  return value;
}

function splitTopLevelAlternatives(src) {
  const out = [];
  let start = 0;
  let depth = 0;
  let inClass = false;
  for (let i = 0; i < src.length; i++) {
    const ch = src[i];
    if (ch === '\\') {
      i++;
      continue;
    }
    if (inClass) {
      if (ch === ']') inClass = false;
      continue;
    }
    if (ch === '[') inClass = true;
    else if (ch === '(') depth++;
    else if (ch === ')') depth--;
    else if (ch === '|' && depth === 0) {
      out.push(src.slice(start, i));
      start = i + 1;
    }
  }
  out.push(src.slice(start));
  return out;
}

/**
 * 只展开主机字面量、字面量并列分组和“一个或多个子域标签”的固定形态。
 * 返回原始主机字符串数组（通配标签用 WILDCARD 占位）。
 */
function expandHostExpression(expr) {
  const LIMIT = 256;

  function product(a, b) {
    if (a.length * b.length > LIMIT) throw new Error(`主机并列展开超过 ${LIMIT} 项`);
    const out = [];
    for (const x of a) for (const y of b) out.push(x + y);
    return [...new Set(out)];
  }

  let pos = 0;
  let acc = [''];

  while (pos < expr.length) {
    const ch = expr[pos];
    let choices;
    if (ch === '(') {
      const close = findGroupEnd(expr, pos);
      let innerStart = pos + 1;
      if (expr.startsWith('?:', innerStart)) innerStart += 2;
      const rawContent = expr.slice(innerStart, close);
      const nextAfterGroup = expr[close + 1] || '';
      const quantifier = ['?', '*', '+'].includes(nextAfterGroup) ? nextAfterGroup : '';
      if (isWildcardLabelGroup(rawContent)) {
        if (quantifier !== '?' && quantifier !== '*' && quantifier !== '+') {
          throw new Error('子域字符类组只能使用 ?、* 或 + 量词');
        }
        choices = quantifier === '+' ? [WILDCARD] : ['', WILDCARD];
        pos = close + 1 + (quantifier ? 1 : 0);
      } else {
        if (quantifier === '*' || quantifier === '+') throw new Error(`不支持重复分组 ${quantifier}`);
        const branches = splitTopLevelAlternatives(rawContent);
        choices = [];
        for (const branch of branches) {
          if (!branch) throw new Error('主机分组包含空分支');
          choices.push(...expandHostExpression(branch));
        }
        choices = [...new Set(choices)];
        if (quantifier === '?') choices.push('');
        else if (quantifier) throw new Error(`不支持的组量词 ${quantifier}`);
        pos = close + 1 + (quantifier ? 1 : 0);
      }
    } else if (ch === '\\') {
      const next = expr[pos + 1];
      if (!next || next === '\\' || /[a-zA-Z\d]/.test(next)) {
        throw new Error(`主机正则含不支持的转义：\\${next || ''}`);
      }
      choices = [next];
      pos += 2;
    } else if ('[]?*+{}^$|'.includes(ch)) {
      throw new Error(`主机正则含不支持的语法：${ch}`);
    } else if (/[a-zA-Z\d.-]/.test(ch)) {
      choices = [ch];
      pos++;
    } else {
      throw new Error(`主机正则含非法字符：${ch}`);
    }
    acc = product(acc, choices);
    if (acc.length > LIMIT) throw new Error(`主机展开超过 ${LIMIT} 项`);
  }
  return [...new Set(acc)];
}

function findHostEnd(rest) {
  let depth = 0;
  let inClass = false;
  for (let i = 0; i < rest.length; i++) {
    const ch = rest[i];
    if (ch === '\\') {
      i++;
      continue;
    }
    if (inClass) {
      if (ch === ']') inClass = false;
      continue;
    }
    if (ch === '[') inClass = true;
    else if (ch === '(') depth++;
    else if (ch === ')') depth--;
    else if (ch === '/' && depth === 0) return i;
  }
  return -1;
}

function extractFromPattern(pattern) {
  let schemes;
  let rest;
  if (pattern.startsWith('^https?://')) {
    schemes = ['https', 'http'];
    rest = pattern.slice('^https?://'.length);
  } else if (pattern.startsWith('^https://')) {
    schemes = ['https'];
    rest = pattern.slice('^https://'.length);
  } else if (pattern.startsWith('^http://')) {
    schemes = ['http'];
    rest = pattern.slice('^http://'.length);
  } else {
    throw new Error('未以 ^https?://（或单一协议）锚定');
  }
  if (!rest) throw new Error('缺少主机表达式');
  const slash = findHostEnd(rest);
  let hostExpr;
  let pathPart;
  if (slash === -1) {
    // 没有显式斜杠时把剩余部分当完整主机表达式；其中的 $ / 通配等会被主机校验拒绝。
    hostExpr = rest;
    pathPart = '/';
  } else {
    hostExpr = rest.slice(0, slash);
    pathPart = rest.slice(slash);
  }
  if (!hostExpr) throw new Error('缺少主机表达式');
  const rawHosts = expandHostExpression(hostExpr);
  const hosts = [...new Set(rawHosts.map(validateHost))].sort();
  const pathPrefix = validatePathPrefix(pathPart);
  return { schemes, hosts, pathPrefix };
}

function aliasForPlugin(id) {
  const parts = id.split(/[^A-Za-z\d]+/).filter(Boolean);
  let name = parts.map((p) => p[0].toUpperCase() + p.slice(1)).join('');
  if (!name) throw new Error(`插件 id 无法生成 alias：${id}`);
  if (/^\d/.test(name)) name = 'P' + name;
  return `com.mustard.app.link.plugin.${name}Link`;
}

function normalizeOverrideRules(entry, pluginId) {
  const rules = [];
  const defaultSchemes = Array.isArray(entry.schemes) ? entry.schemes : ['https', 'http'];
  for (const [idx, raw] of (entry.rules || []).entries()) {
    const schemes = [...new Set((raw.schemes || defaultSchemes).map((s) => String(s).toLowerCase()))].sort();
    if (!schemes.length || schemes.some((s) => s !== 'http' && s !== 'https')) {
      throw new Error(`覆盖表 ${pluginId} 第 ${idx + 1} 条规则的 schemes 只能包含 http/https`);
    }
    if (!Array.isArray(raw.hosts) || !raw.hosts.length) {
      throw new Error(`覆盖表 ${pluginId} 第 ${idx + 1} 条规则缺少 hosts`);
    }
    const hosts = [...new Set(raw.hosts.map(validateHostPatternInput))].sort();
    const paths = raw.pathPrefixes || (raw.pathPrefix ? [raw.pathPrefix] : null);
    if (!Array.isArray(paths) || !paths.length) {
      throw new Error(`覆盖表 ${pluginId} 第 ${idx + 1} 条规则缺少 pathPrefixes`);
    }
    for (const p of paths) rules.push({ schemes, hosts, pathPrefix: validatePathPrefix(p) });
  }
  return rules;
}

function normalizeRules(rules) {
  const map = new Map();
  for (const r of rules) {
    const schemes = [...new Set(r.schemes)].sort();
    const hosts = [...new Set(r.hosts)].sort();
    const pathPrefix = r.pathPrefix;
    if (!schemes.length || !hosts.length) continue;
    const key = `${schemes.join(',')}\u0000${hosts.join(',')}\u0000${pathPrefix}`;
    map.set(key, { schemes, hosts, pathPrefix });
  }
  return [...map.values()].sort((a, b) => {
    const ka = `${a.pathPrefix}\u0000${a.schemes.join(',')}\u0000${a.hosts.join(',')}`;
    const kb = `${b.pathPrefix}\u0000${b.schemes.join(',')}\u0000${b.hosts.join(',')}`;
    return ka < kb ? -1 : ka > kb ? 1 : 0;
  });
}

function main() {
  if (!fs.existsSync(pluginsDir) || !fs.statSync(pluginsDir).isDirectory()) {
    throw new Error(`插件目录不存在：${pluginsDir}`);
  }
  let overrides = {};
  if (fs.existsSync(overridesFile)) {
    const parsed = readJson(overridesFile);
    overrides = parsed.overrides || {};
  }
  const warnings = [];
  const report = [];
  const aliasSeen = new Map();
  const pluginDirs = fs.readdirSync(pluginsDir, { withFileTypes: true })
    .filter((d) => d.isDirectory() && fs.existsSync(path.join(pluginsDir, d.name, 'plugin.json')))
    .map((d) => d.name)
    .sort();

  const plugins = [];
  for (const dir of pluginDirs) {
    const manifestFile = path.join(pluginsDir, dir, 'plugin.json');
    const manifest = readJson(manifestFile);
    const id = String(manifest.id || dir).trim();
    const name = String(manifest.name || id);
    const type = String(manifest.type || 'media');
    const patterns = Array.isArray(manifest.match) ? manifest.match.filter((m) => typeof m === 'string') : [];
    const autoRules = [];
    let autoOk = 0;
    const pluginWarnings = [];
    for (const pattern of patterns) {
      try {
        const rule = extractFromPattern(pattern);
        autoRules.push(rule);
        autoOk++;
      } catch (e) {
        const message = `跳过 ${pattern}：${e.message}`;
        warnings.push({ plugin: id, message });
        pluginWarnings.push({ pattern, reason: e.message });
      }
    }
    let finalRules;
    let source;
    let overrideReason = '';
    if (Object.prototype.hasOwnProperty.call(overrides, id)) {
      const entry = overrides[id];
      finalRules = normalizeRules(normalizeOverrideRules(entry, id));
      if (!finalRules.length) throw new Error(`覆盖表 ${id} 没有生成任何有效规则`);
      source = 'override';
      overrideReason = String(entry.reason || '');
    } else {
      finalRules = normalizeRules(autoRules);
      source = finalRules.length ? 'auto' : 'unsupported';
    }
    const alias = finalRules.length ? aliasForPlugin(id) : null;
    if (alias) {
      if (aliasSeen.has(alias)) throw new Error(`别名冲突：${id} 与 ${aliasSeen.get(alias)} 都生成 ${alias}`);
      aliasSeen.set(alias, id);
    }
    const first = finalRules[0];
    const sampleHost = first ? (first.hosts.find((h) => !h.startsWith('*.')) || first.hosts[0]) : '';
    const sample = first ? `${sampleHost}${first.pathPrefix}` : '';
    const entry = {
      id,
      name,
      type,
      alias,
      source,
      sample,
      rules: finalRules
    };
    if (source === 'override') {
      entry.overrideReason = overrideReason;
      entry.autoMatchedPatterns = autoOk;
    }
    if (pluginWarnings.length) entry.skippedPatterns = pluginWarnings;
    plugins.push(entry);
    report.push({
      id, type, name, patterns: patterns.length, autoOk, autoSkipped: pluginWarnings.length,
      source, rules: finalRules.length, hosts: new Set(finalRules.flatMap((r) => r.hosts)).size,
      sample
    });
  }

  const knownIds = new Set(plugins.map((p) => p.id));
  for (const id of Object.keys(overrides)) {
    if (!knownIds.has(id)) warnings.push({ plugin: id, message: '覆盖表里的插件 id 不在本次插件目录中（已忽略）' });
  }
  plugins.sort((a, b) => a.id.localeCompare(b.id));
  const output = {
    schemaVersion: 1,
    generatedBy: 'tools/generate-link-filters.mjs',
    sourceManifests: '../Mustard-Plugins/plugins/*/plugin.json',
    description: 'Commit this generated file. Gradle builds and CI read only this file; they never read Mustard-Plugins or use the network.',
    plugins
  };
  const text = JSON.stringify(output, null, 2) + '\n';

  for (const w of warnings) console.warn(`[WARN] ${w.plugin}: ${w.message}`);
  console.log(`\n插件 | 类型 | 自动命中 | 自动跳过 | 最终来源 | 规则数 | 主机数 | 样例`);
  console.log(`---|---|---:|---:|---|---:|---:|---`);
  for (const r of report) {
    console.log(`${r.id} | ${r.type} | ${r.autoOk}/${r.patterns} | ${r.autoSkipped} | ${r.source} | ${r.rules} | ${r.hosts} | ${r.sample}`);
  }
  console.log(`\n合计 ${plugins.length} 个插件；自动提取 ${report.filter((r) => r.source === 'auto').length} 个，手工覆盖 ${report.filter((r) => r.source === 'override').length} 个，未覆盖 ${report.filter((r) => r.source === 'unsupported').length} 个；警告 ${warnings.length} 条。`);

  if (checkOnly) {
    const current = fs.existsSync(outFile) ? fs.readFileSync(outFile, 'utf8') : null;
    if (current !== text) {
      console.error(`产物不是最新：${outFile}。请运行 node tools/generate-link-filters.mjs`);
      process.exitCode = 1;
    } else {
      console.log(`产物已是最新：${outFile}`);
    }
  } else {
    fs.mkdirSync(path.dirname(outFile), { recursive: true });
    fs.writeFileSync(outFile, text, 'utf8');
    console.log(`已写出：${outFile}`);
  }
}

main();
