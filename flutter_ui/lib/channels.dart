part of 'main.dart';

// 入口、渠道分配与当前会话共用同一份可见范围。宿主仍会独立校验每次变更。
List<Wire> _agentOptions(Wire data, String program) =>
    records(data['profiles']).where((p) {
      if (program == 'ANTIGRAVITY' && data['managedAntigravity'] != true)
        return false;
      if (!_canChoose(p, program)) return false;
      final kind = p['provider'];
      if (!(((data['compatible'] as Map? ?? {})[kind] as List?)?.contains(
            program,
          ) ??
          false))
        return false;
      return p['shared'] == true ||
          _supportsEndpoint(program, kind, p['baseUrl'] as String? ?? '');
    }).toList();

List<String> _channelModels(Wire row) {
  final models = row['models'];
  if (models is List) return models.whereType<String>().toList();
  return [if (row['model'] case final String m when m.isNotEmpty) m];
}

List<String> _scopeModels(Wire row, String program) {
  final all = _channelModels(row);
  final limit = (row['modelAccess'] as Map?)?[program];
  if (limit is! List) return all;
  final allowed = limit.toSet();
  return all.where(allowed.contains).toList();
}

bool _canChoose(Wire row, String program) {
  if (row['enabled'] == false || row['available'] == false) return false;
  if (program == 'ANTIGRAVITY' &&
      (row['antigravity'] != true ||
          row['canGrantAntigravity'] != true ||
          row['shared'] != true ||
          row['signedIn'] == false ||
          row['revision'] is! String ||
          (row['revision'] as String).isEmpty ||
          row['visible'] is! List))
    return false;
  if (row['visible'] case final List visible when !visible.contains(program))
    return false;
  if (row['shared'] == true || (row['modelAccess'] as Map?)?[program] != null) {
    return _scopeModels(row, program).isNotEmpty;
  }
  return true;
}

bool _needsChoice(Wire row, String program) =>
    (row['needsChoice'] as List?)?.contains(program) == true;

String _choiceFor(Wire row, String program) {
  if (_needsChoice(row, program)) return '';
  final preferred = (row['choices'] as Map?)?[program];
  final fallback = row['model'] as String? ?? '';
  final ids = _scopeModels(row, program);
  if (preferred is String &&
      preferred.isNotEmpty &&
      (row['shared'] != true || ids.contains(preferred)))
    return preferred;
  return ids.contains(fallback) ? fallback : ids.firstOrNull ?? '';
}

String _channelRoute(Wire row) =>
    row['account'] == true && !_isPlan(row) && !_isDeepSeek(row)
    ? row['provider'] as String
    : 'douya-${row['id']}';

String _channelLabel(Wire? row, String id) {
  final name = (row?['modelNames'] as Map?)?[id];
  return name is String && name.trim().isNotEmpty ? name : _modelLabel(id);
}

// 已保存的可见范围和完整目录沿用列表。部分目录只能供本次选择，不替换原有模型。
typedef _ModelCatalog = ({List<String> models, bool complete});

_ModelCatalog _readCatalog(Object? response) {
  if (response is List)
    return (models: response.cast<String>(), complete: true);
  if (response is Map &&
      response['complete'] == false &&
      response['models'] is List) {
    return (
      models: (response['models'] as List).cast<String>(),
      complete: false,
    );
  }
  throw PlatformException(code: 'catalog', message: '获取模型失败，请重试');
}

Future<List<String>?> _pickModels(
  BuildContext context, {
  required String title,
  required List<String> catalog,
  required Iterable<String> initial,
  bool allowEmpty = false,
  bool complete = true,
  bool chooseDefault = false,
  Wire? channel,
}) => showModalBottomSheet<List<String>>(
  context: context,
  sheetAnimationStyle: panelMotion(context),
  useSafeArea: true,
  isScrollControlled: true,
  builder: (context) => _MultiModelList(
    title,
    catalog,
    initial,
    allowEmpty,
    channel,
    complete,
    chooseDefault: chooseDefault,
  ),
);

class _MultiModelList extends StatefulWidget {
  const _MultiModelList(
    this.title,
    this.catalog,
    this.initial,
    this.allowEmpty,
    this.channel,
    this.complete, {
    required this.chooseDefault,
  });
  final String title;
  final List<String> catalog;
  final Iterable<String> initial;
  final bool allowEmpty;
  final bool complete;
  final bool chooseDefault;
  final Wire? channel;
  @override
  State<_MultiModelList> createState() => _MultiModelListState();
}

class _MultiModelListState extends State<_MultiModelList> {
  late Set<String> selected = widget.initial.toSet();
  late final models = {...widget.catalog, ...widget.initial}.toList();
  final search = TextEditingController();
  bool onlySelected = false;

  @override
  void dispose() {
    search.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    // 搜索和筛选只改变展示，确认时仍提交完整的选择与原来的默认顺序。
    final query = search.text.trim().toLowerCase();
    final shown = models
        .where(
          (id) =>
              (!onlySelected || selected.contains(id)) &&
              (_modelMatches(id, query) ||
                  _modelMatches(_channelLabel(widget.channel, id), query)),
        )
        .toList();
    final all = shown.isNotEmpty && shown.every(selected.contains);
    final batchLabel = switch ((all, query.isEmpty, onlySelected)) {
      (true, true, true) => '清空已选',
      (true, true, false) => '取消全选',
      (true, false, _) => '取消选中结果',
      (false, true, _) => '全选',
      (false, false, _) => '全选结果',
    };
    final theme = Theme.of(context);
    final inset = MediaQuery.viewInsetsOf(context).bottom;
    return Padding(
      padding: EdgeInsets.only(bottom: inset),
      child: SafeArea(
        top: false,
        child: ConstrainedBox(
          constraints: BoxConstraints(
            maxHeight: MediaQuery.sizeOf(context).height * .83,
          ),
          child: LayoutBuilder(
            builder: (context, box) {
              final compact = box.maxHeight < 288;
              final narrow =
                  box.maxWidth <
                  180 + 9 * MediaQuery.textScalerOf(context).scale(14);
              return Column(
                children: [
                  if (!compact)
                    Padding(
                      padding: const EdgeInsets.fromLTRB(20, 18, 20, 10),
                      child: SizedBox(
                        width: double.infinity,
                        child: Wrap(
                          alignment: WrapAlignment.spaceBetween,
                          crossAxisAlignment: WrapCrossAlignment.center,
                          spacing: 8,
                          runSpacing: 4,
                          children: [
                            Text(
                              widget.title,
                              style: theme.textTheme.titleMedium,
                              maxLines: 1,
                              overflow: TextOverflow.ellipsis,
                            ),
                            Text(
                              '已选 ${selected.length} / ${models.length}',
                              style: theme.textTheme.bodySmall,
                            ),
                          ],
                        ),
                      ),
                    ),
                  if (!widget.complete && !compact)
                    Text('仅获取部分模型，可返回手动添加', style: theme.textTheme.bodySmall),
                  if (box.maxHeight > 126)
                    Padding(
                      key: const ValueKey('model-search'),
                      padding: const EdgeInsets.fromLTRB(16, 6, 16, 6),
                      child: Row(
                        children: [
                          Expanded(
                            child: TextField(
                              controller: search,
                              autocorrect: false,
                              textInputAction: TextInputAction.search,
                              onChanged: (_) => setState(() {}),
                              decoration: InputDecoration(
                                hintText: !widget.complete && compact
                                    ? '搜索已获取的部分模型'
                                    : '搜索模型',
                                isDense: true,
                                prefixIcon: search.text.isEmpty
                                    ? const Icon(Icons.search_rounded)
                                    : IconButton(
                                        tooltip: '清除搜索',
                                        icon: const Icon(Icons.close_rounded),
                                        onPressed: () => setState(search.clear),
                                      ),
                              ),
                            ),
                          ),
                          const SizedBox(width: 8),
                          if (narrow)
                            IconButton.filledTonal(
                              tooltip: '只看已选',
                              isSelected: onlySelected,
                              icon: const Icon(Icons.filter_list_rounded),
                              selectedIcon: const Icon(
                                Icons.filter_alt_rounded,
                              ),
                              onPressed: () =>
                                  setState(() => onlySelected = !onlySelected),
                            )
                          else
                            FilterChip(
                              avatar: Icon(
                                onlySelected
                                    ? Icons.check_rounded
                                    : Icons.filter_list_rounded,
                                size: 18,
                              ),
                              showCheckmark: false,
                              selected: onlySelected,
                              label: const Text('只看已选'),
                              onSelected: (value) =>
                                  setState(() => onlySelected = value),
                            ),
                        ],
                      ),
                    ),
                  Expanded(
                    child: shown.isEmpty
                        ? Center(
                            child: Text(
                              !onlySelected
                                  ? '没有匹配的模型'
                                  : selected.isEmpty
                                  ? '尚未选择模型'
                                  : '已选模型中没有匹配项',
                            ),
                          )
                        : ListView.builder(
                            key: ValueKey((query, onlySelected)),
                            keyboardDismissBehavior:
                                ScrollViewKeyboardDismissBehavior.onDrag,
                            itemCount: shown.length,
                            itemBuilder: (context, index) {
                              final id = shown[index];
                              final added = selected.contains(id);
                              final known = _channelLabel(widget.channel, id);
                              final tile = CheckboxListTile(
                                controlAffinity:
                                    ListTileControlAffinity.leading,
                                value: added,
                                selected: added,
                                title: Text(
                                  known,
                                  maxLines: 2,
                                  overflow: TextOverflow.ellipsis,
                                ),
                                subtitle: known == id
                                    ? null
                                    : Text(
                                        id,
                                        maxLines: 1,
                                        overflow: TextOverflow.ellipsis,
                                      ),
                                onChanged: (v) => setState(() {
                                  if (v == true) {
                                    selected.add(id);
                                  } else {
                                    selected.remove(id);
                                  }
                                }),
                              );
                              if (!widget.chooseDefault) return tile;
                              final primary = added && selected.first == id;
                              // 与勾选区域分开，设置默认值不改变勾选状态，返回时可放弃修改。
                              return Row(
                                children: [
                                  Expanded(child: tile),
                                  if (!added)
                                    const SizedBox(width: 48)
                                  else
                                    IconButton(
                                      tooltip: primary
                                          ? '当前默认模型 $id'
                                          : '将 $id 设为默认',
                                      icon: Icon(
                                        primary
                                            ? Icons.star_rounded
                                            : Icons.star_border_rounded,
                                        color: primary
                                            ? theme.colorScheme.primary
                                            : null,
                                      ),
                                      onPressed: () => setState(
                                        () => selected = {id, ...selected},
                                      ),
                                    ),
                                ],
                              );
                            },
                          ),
                  ),
                  const Divider(height: 1),
                  Padding(
                    padding: EdgeInsets.symmetric(
                      horizontal: 12,
                      vertical: compact ? 0 : 8,
                    ),
                    child: Row(
                      mainAxisAlignment: MainAxisAlignment.spaceBetween,
                      children: [
                        if (shown.isEmpty)
                          TextButton(
                            onPressed: () => setState(() {
                              search.clear();
                              onlySelected = false;
                            }),
                            child: const Text('重置筛选'),
                          )
                        else
                          Flexible(
                            child: TextButton(
                              onPressed: () => setState(() {
                                if (all) {
                                  selected.removeAll(shown);
                                } else {
                                  selected.addAll(shown);
                                }
                              }),
                              child: Text(
                                batchLabel,
                                maxLines: 1,
                                overflow: TextOverflow.ellipsis,
                              ),
                            ),
                          ),
                        FilledButton(
                          onPressed:
                              (!widget.allowEmpty && selected.isEmpty) ||
                                  selected.length > 1000
                              ? null
                              : () => Navigator.pop(context, selected.toList()),
                          child: Text(
                            selected.length > 1000
                                ? '最多 1000 个'
                                : '确定（${selected.length}）',
                          ),
                        ),
                      ],
                    ),
                  ),
                ],
              );
            },
          ),
        ),
      ),
    );
  }
}

class _ChannelScope extends StatefulWidget {
  const _ChannelScope(this.row, this.clients, {this.specs});
  final _SpecCatalog? specs;
  final Wire row;
  final List<String> clients;
  @override
  State<_ChannelScope> createState() => _ChannelScopeState();
}

class _ChannelScopeState extends State<_ChannelScope> {
  late final active =
      ((widget.row['visible'] as List?)?.cast<String>() ?? widget.clients)
          .where(
            (id) => id != 'ANTIGRAVITY' || widget.row['antigravity'] == true,
          )
          .toSet();
  late final catalog = _channelModels(widget.row);
  final editedLimits = <String>{};
  late final limits = <String, List<String>>{
    for (final id in widget.clients)
      if ((widget.row['modelAccess'] as Map?)?[id] is List)
        id: _scopeModels(widget.row, id),
  };

  Future<void> _models(String id) async {
    // 隐藏的助手对任何模型都没有使用权。只有用户明确打开开关时才恢复旧范围。
    final visible = active.contains(id);
    final previous = visible ? (limits[id] ?? catalog) : const <String>[];
    final result = await _pickModels(
      context,
      title: '${_sourceName(id)} 可用模型',
      catalog: catalog,
      initial: previous,
      allowEmpty: true,
      channel: widget.row,
    );
    if (result == null || !mounted) return;
    // 当前目录可能只是账号的一部分。原样确认不改变限制，也不能重新打开已经隐藏的助手。
    if (result.length == previous.length &&
        previous.toSet().containsAll(result)) {
      return;
    }
    setState(() {
      editedLimits.add(id);
      // 首次从模型列表开通时，只授权本次点选的模型，不自动包括将来新增的模型。
      if (visible && result.length == catalog.length) {
        limits.remove(id);
      } else {
        limits[id] = result;
      }
      if (result.isEmpty) {
        active.remove(id);
      } else {
        active.add(id);
      }
    });
  }

  // 目录暂时缺少原模型时，可见性开关不能自动授予所有其他模型。
  void _enable(String id, bool value) {
    if (value) {
      active.add(id);
    } else {
      active.remove(id);
    }
  }

  @override
  Widget build(BuildContext context) {
    final bulk = widget.clients.where((id) => id != 'ANTIGRAVITY');
    final all = active.containsAll(bulk);
    final theme = Theme.of(context);
    return StudioBackdrop(
      child: Scaffold(
        backgroundColor: Colors.transparent,
        appBar: AppBar(
          backgroundColor: Colors.transparent,
          title: const Text('可见范围'),
          centerTitle: true,
          actions: [
            TextButton(
              onPressed: () => Navigator.of(context).pop(<String, dynamic>{
                'visible': widget.clients.where(active.contains).toList(),
                'modelAccess': limits,
                if (editedLimits.isNotEmpty &&
                    (_isPlan(widget.row) || _isDeepSeek(widget.row)))
                  'editedLimits': editedLimits.toList(),
                if (widget.clients.contains('ANTIGRAVITY'))
                  'antigravity': active.contains('ANTIGRAVITY'),
              }),
              child: const Text('保存'),
            ),
          ],
        ),
        body: SafeArea(
          child: Align(
            alignment: Alignment.topCenter,
            child: ConstrainedBox(
              constraints: const BoxConstraints(maxWidth: 620),
              child: ListView(
                padding: const EdgeInsets.all(16),
                children: [
                  Text(
                    widget.row['name'] as String,
                    style: theme.textTheme.titleLarge,
                  ),
                  const SizedBox(height: 6),
                  Wrap(
                    spacing: 8,
                    crossAxisAlignment: WrapCrossAlignment.center,
                    children: [
                      Text(
                        '${catalog.length} 个模型 · 已开放给 ${active.length} 个助手',
                        style: theme.textTheme.bodyMedium?.copyWith(
                          color: theme.colorScheme.onSurfaceVariant,
                        ),
                      ),
                      if (widget.specs case final catalog?)
                        TextButton(
                          onPressed: () => catalog.open(context),
                          child: const Text('模型详情'),
                        ),
                    ],
                  ),
                  const SizedBox(height: 12),
                  _HubGroup('', [
                    SwitchListTile.adaptive(
                      value: all,
                      onChanged: (v) => setState(() {
                        for (final id in bulk) {
                          _enable(id, v);
                        }
                      }),
                      title: Text(
                        widget.clients.contains('ANTIGRAVITY')
                            ? '其他所有助手'
                            : '全部助手',
                      ),
                      subtitle: widget.clients.contains('ANTIGRAVITY')
                          ? const Text('Antigravity 单独授权')
                          : null,
                    ),
                    for (final id in widget.clients)
                      ListTile(
                        leading: _AgentMark(id),
                        title: Text(_sourceName(id)),
                        onTap: catalog.isEmpty ? null : () => _models(id),
                        subtitle: Row(
                          mainAxisSize: MainAxisSize.min,
                          children: [
                            Flexible(
                              child: Text(
                                !active.contains(id)
                                    ? '已隐藏'
                                    : limits.containsKey(id)
                                    ? '${limits[id]!.length} / ${catalog.length} 个模型'
                                    : '全部模型',
                                style: TextStyle(
                                  color: active.contains(id)
                                      ? theme.colorScheme.primary
                                      : null,
                                ),
                              ),
                            ),
                            if (catalog.isNotEmpty)
                              const Icon(Icons.expand_more_rounded, size: 16),
                          ],
                        ),
                        trailing: Semantics(
                          label: '向${_sourceName(id)}开放',
                          child: Switch.adaptive(
                            value: active.contains(id),
                            onChanged: (value) =>
                                setState(() => _enable(id, value)),
                          ),
                        ),
                      ),
                  ]),
                ],
              ),
            ),
          ),
        ),
      ),
    );
  }
}
