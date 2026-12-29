part of 'main.dart';

// 使用与用量页相同的本机目录代次，只接受已保存的完整模型 ID。
_SpecCatalog? _savedSpecs(
  BuildContext context,
  ChatModel chat,
  ValueNotifier<_UsageOwner?> source,
  Wire row,
) {
  final owner = source.value;
  final models = row['models'];
  if (owner == null ||
      row['modelSpecAvailable'] != true ||
      models is! List ||
      models.isEmpty ||
      models.length > 1000 ||
      row['account'] == true && row['signedIn'] != true)
    return null;
  final identity = {
    'scope': owner.scope,
    'profileId': row['id'],
    'revision': row['revision'],
    'editRevision': row['editRevision'],
  };
  if (identity.values.any((v) => v is! String || v.trim().isEmpty)) return null;
  final declared = row['modelNames'];
  final names = <String, String>{};
  for (final id in models) {
    if (id is! String ||
        id.isEmpty ||
        id.length > 180 ||
        _usageName(id, '') != id)
      continue;
    names[id] = _usageName(
      declared is Map ? declared[id] : null,
      _modelLabel(id),
    );
  }
  if (names.isEmpty) return null;
  Record session() => (
    chat.id,
    chat.modelTicket,
    chat.text('program'),
    chat.text('currentModel'),
    chat.text('currentProvider'),
    chat.text('currentChannelId'),
  );
  final before = session();
  bool current() =>
      context.mounted &&
      source.value == owner &&
      _localUsageOwner(chat, owner.request) == owner &&
      session() == before;
  if (!current()) return null;
  return _SpecCatalog(
    chat,
    current,
    Listenable.merge([chat, source]),
    identity,
    {'name': _usageName(row['name'], '本机渠道'), 'modelNames': names},
    names.keys.toList(),
  );
}

class _SpecCatalog {
  const _SpecCatalog(
    this.chat,
    this.current,
    this.changes,
    this.identity,
    this.labels,
    this.ids,
  );
  final ChatModel chat;
  final bool Function() current;
  final Listenable changes;
  final Wire identity, labels;
  final List<String> ids;

  PopupMenuItem<String> menu(BuildContext context) => PopupMenuItem<String>(
    onTap: () => open(context),
    child: const Text('模型详情'),
  );

  Future<String?> choose(
    BuildContext context, {
    String selected = '',
    bool Function()? valid,
  }) => _selectSavedModel(
    context,
    ids,
    labels,
    '模型详情',
    selectedModel: selected,
    grant: (chat: chat, current: valid ?? current),
  );

  Future<void> open(BuildContext context) async {
    if (!current() ||
        !context.mounted ||
        ModalRoute.of(context)?.isCurrent != true)
      return;
    final id = ids.length == 1 ? ids.first : await choose(context);
    if (!context.mounted ||
        !current() ||
        id == null ||
        !ids.contains(id) ||
        ModalRoute.of(context)?.isCurrent != true)
      return;
    await _pushHub(context, _SpecPage(this, id));
  }
}

// 用户保存的值和本机实际采用的值分开。供应商调低上限后两者可以不同。
class _ModelSpec {
  const _ModelSpec(
    this.version,
    this.saved,
    this.effective,
    this.limit,
    this.facts,
  );
  final String version;
  final int? saved, effective;
  final int limit;
  final Map facts;

  factory _ModelSpec.read(Object? raw, Wire identity) {
    if (raw is! Map ||
        raw['v'] is! int ||
        raw['v'] != 1 ||
        identity.entries.any((e) => raw[e.key] != e.value))
      throw const FormatException();
    final revision = raw['specRevision'];
    final settings = raw['settings'],
        effective = raw['effective'],
        facts = raw['facts'];
    if (revision is! String ||
        revision.trim().isEmpty ||
        settings is! Map ||
        effective is! Map ||
        effective['appliesTo'] != 'managedLocalCli' ||
        facts is! Map) {
      throw const FormatException();
    }
    int positive(Object? n) {
      if (n is! int || n < 1 || n > 2147483647) throw const FormatException();
      return n;
    }

    final max = positive(effective['outputCapLimit']);
    final cap = settings.containsKey('outputCap')
        ? positive(settings['outputCap'])
        : null;
    final applied = effective.containsKey('outputCap')
        ? positive(effective['outputCap'])
        : null;
    if (applied != null && (cap == null || applied > cap || applied > max))
      throw const FormatException();
    return _ModelSpec(revision, cap, applied, max, facts);
  }
}

class _SpecPage extends StatefulWidget {
  const _SpecPage(this.catalog, this.initial);
  final _SpecCatalog catalog;
  final String initial;
  @override
  State<_SpecPage> createState() => _SpecPageState();
}

class _SpecPageState extends State<_SpecPage> with WidgetsBindingObserver {
  final _input = TextEditingController();
  late String _id = widget.initial;
  _SpecCatalog get catalog => widget.catalog;
  _ModelSpec? _spec;
  int _request = 0;
  bool _gone = false, _saving = false;
  String? _error, _notice;

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
    catalog.changes.addListener(_check);
    WidgetsBinding.instance.addPostFrameCallback((_) {
      if (mounted) _load(_id);
    });
  }

  @override
  void dispose() {
    catalog.changes.removeListener(_check);
    WidgetsBinding.instance.removeObserver(this);
    _input.dispose();
    super.dispose();
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    if (state != AppLifecycleState.resumed) _invalidate();
  }

  void _check() {
    if (!catalog.current()) _invalidate();
  }

  void _invalidate() {
    if (!mounted || _gone) return;
    ++_request;
    setState(() {
      _gone = true;
      _spec = null;
      _input.clear();
    });
  }

  bool _valid() => mounted && !_gone && catalog.current();
  bool _front() => _valid() && ModalRoute.of(context)?.isCurrent == true;

  Future<void> _choose() async {
    if (!_front() || _saving) return;
    FocusManager.instance.primaryFocus?.unfocus();
    final id = await catalog.choose(context, selected: _id, valid: _valid);
    if (_front() && id != null && id != _id) await _load(id);
  }

  Future<void> _load(String model, {_ModelSpec? update, int? cap}) async {
    if (!_front() || _saving || !catalog.ids.contains(model)) return;
    if (update != null &&
        (!identical(_spec, update) ||
            model != _id ||
            cap == update.saved ||
            cap != null && (cap < 1 || cap > update.limit)))
      return;
    final identity = {...catalog.identity, 'modelId': model};
    final request = ++_request;
    final writing = update != null;
    if (writing) FocusScope.of(context).unfocus();
    setState(() {
      _id = model;
      _saving = writing;
      _notice = _error = null;
      if (!writing) {
        _spec = null;
        _input.clear();
      }
    });
    bool live() =>
        _valid() &&
        request == _request &&
        _id == model &&
        ModalRoute.of(context)?.isActive == true;
    try {
      final raw = await catalog.chat.query(
        writing ? 'hubSetModelSpec' : 'hubModelSpec',
        {
          ...identity,
          'v': 1,
          if (writing) ...{
            'specRevision': update.version,
            'patch': {'outputCap': cap},
          },
        },
      );
      if (!live()) return;
      final next = _ModelSpec.read(raw, identity);
      if (writing && (next.saved != cap || next.version == update.version))
        throw const FormatException();
      setState(() {
        _saving = false;
        _spec = next;
        _input.text = next.saved?.toString() ?? '';
        if (writing) _notice = cap == null ? '已恢复默认' : '已保存';
      });
    } catch (_) {
      // 写入结果不确定时必须重读，不能自动重发或者把错误正文带到界面。
      if (live())
        setState(() {
          _spec = null;
          _saving = false;
          _input.clear();
          _error = writing ? '无法确认修改，请重新读取' : '暂时无法读取模型详情';
        });
    }
  }

  Widget _editor(_ModelSpec spec) {
    final theme = Theme.of(context);
    final draft = _input.text.trim();
    final changed = draft != (spec.saved?.toString() ?? '');
    final number = RegExp(r'^[0-9]{1,10}$').hasMatch(draft)
        ? int.tryParse(draft)
        : null;
    final valid = number != null && number > 0 && number <= spec.limit;
    final current = spec.effective;
    final summary = current == null
        ? spec.saved == null
              ? '跟随助手请求'
              : '已设置，当前未生效'
        : current == spec.saved
        ? '当前最多 ${_usageNumber(current)} Token'
        : '已设 ${_usageNumber(spec.saved!)}，当前最多 ${_usageNumber(current)} Token';
    return _HubGroup('输出上限', [
      Padding(
        padding: const EdgeInsets.all(16),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.stretch,
          children: [
            Semantics(
              liveRegion: true,
              child: Text(
                _notice == null ? summary : '$_notice · $summary',
                style: theme.textTheme.titleMedium,
              ),
            ),
            const SizedBox(height: 6),
            Text(
              '从下次本机模型请求起生效。助手要求更少时，按较低上限执行。',
              style: theme.textTheme.bodySmall?.copyWith(
                color: theme.colorScheme.onSurfaceVariant,
              ),
            ),
            const SizedBox(height: 16),
            TextField(
              key: const ValueKey('model-cap'),
              controller: _input,
              enabled: !_saving,
              autocorrect: false,
              enableSuggestions: false,
              keyboardType: TextInputType.number,
              textInputAction: TextInputAction.done,
              decoration: InputDecoration(
                labelText: '每次最多输出',
                hintText: spec.limit == 2147483647
                    ? '跟随助手'
                    : '1 至 ${_usageNumber(spec.limit)}',
                suffixText: 'Token',
                border: const OutlineInputBorder(),
                errorText: changed && !valid
                    ? '请输入 1 至 ${_usageNumber(spec.limit)} 的整数'
                    : null,
                errorMaxLines: 3,
              ),
              onChanged: (_) => setState(() => _notice = null),
            ),
            const SizedBox(height: 10),
            Wrap(
              alignment: WrapAlignment.end,
              spacing: 8,
              crossAxisAlignment: WrapCrossAlignment.center,
              children: [
                if (spec.saved != null)
                  TextButton(
                    onPressed: _saving ? null : () => _load(_id, update: spec),
                    child: const Text('恢复默认'),
                  ),
                FilledButton(
                  onPressed: _saving || !valid || number == spec.saved
                      ? null
                      : () => _load(_id, update: spec, cap: number),
                  child: Text(_saving ? '保存中…' : '保存上限'),
                ),
              ],
            ),
          ],
        ),
      ),
    ]);
  }

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final spec = _spec;
    final name = _channelLabel(catalog.labels, _id);
    return StudioBackdrop(
      child: Scaffold(
        backgroundColor: Colors.transparent,
        appBar: AppBar(
          title: const Text('模型详情'),
          centerTitle: true,
          backgroundColor: Colors.transparent,
        ),
        body: SafeArea(
          top: false,
          child: Align(
            alignment: Alignment.topCenter,
            child: ConstrainedBox(
              constraints: const BoxConstraints(maxWidth: 620),
              child: ListView(
                padding: const EdgeInsets.fromLTRB(16, 8, 16, 24),
                keyboardDismissBehavior:
                    ScrollViewKeyboardDismissBehavior.onDrag,
                children: [
                  if (!_valid())
                    const Text('本页已失效，请返回后重新打开')
                  else ...[
                    _HubGroup(catalog.labels['name'] as String, [
                      ListTile(
                        title: Text(name),
                        subtitle: name == _id ? null : Text(_id),
                        trailing: catalog.ids.length == 1
                            ? null
                            : const Icon(Icons.unfold_more_rounded),
                        onTap: _saving || catalog.ids.length == 1
                            ? null
                            : _choose,
                      ),
                    ]),
                    if (_error != null)
                      _HubGroup('', [
                        _HubRow(
                          Icons.refresh_rounded,
                          _error!,
                          () => _load(_id),
                          detail: '点此重新读取',
                        ),
                      ])
                    else if (spec == null)
                      const LinearProgressIndicator()
                    else ...[
                      _editor(spec),
                      _HubGroup('模型能力', [
                        for (final field in _specFields.entries)
                          _SpecFact(
                            field.key,
                            field.value,
                            spec.facts[field.key],
                          ),
                      ]),
                      Text('各助手实际支持的能力可能不同。', style: theme.textTheme.bodySmall),
                    ],
                  ],
                ],
              ),
            ),
          ),
        ),
      ),
    );
  }
}

const _specFields = {
  'context': '上下文窗口',
  'inputLimit': '最大输入',
  'outputLimit': '最大输出',
  'imageInput': '图片输入',
  'tools': '工具调用',
  'reasoning': '思考',
  'efforts': '思考档位',
};

class _SpecFact extends StatelessWidget {
  const _SpecFact(this.field, this.label, this.fact);
  final String field, label;
  final Object? fact;
  static const _levels = {
    'none': '关闭',
    'minimal': '最低',
    'low': '低',
    'medium': '中',
    'high': '高',
    'xhigh': '极高',
    'max': '最高',
    'ultra': '超高',
  };

  String? _value(Object? raw) {
    if (field == 'efforts') {
      if (raw is! List) return null;
      final levels = raw.map((key) => _levels[key]).whereType<String>().toSet();
      return levels.isEmpty ? null : levels.join('、');
    }
    if (const {'imageInput', 'tools', 'reasoning'}.contains(field)) {
      return raw is bool
          ? raw
                ? '支持'
                : '不支持'
          : null;
    }
    return raw is int && raw > 0 && raw <= 2147483647
        ? '${_usageNumber(raw)} Token'
        : null;
  }

  @override
  Widget build(BuildContext context) {
    final row = fact;
    final source = switch (row is Map ? row['source'] : null) {
      'catalog' => '供应商目录',
      'gateway' => '网关声明',
      _ => null,
    };
    final value = source != null && row is Map ? _value(row['value']) : null;
    final theme = Theme.of(context);
    final caption = theme.textTheme.bodySmall?.copyWith(
      color: theme.colorScheme.onSurfaceVariant,
    );
    return Padding(
      padding: const EdgeInsets.symmetric(horizontal: 16, vertical: 11),
      child: LayoutBuilder(
        builder: (context, box) {
          final stack =
              MediaQuery.textScalerOf(
                    context,
                  ).scale(theme.textTheme.bodyMedium?.fontSize ?? 14) *
                  13 >
              box.maxWidth;
          final info = Column(
            crossAxisAlignment: stack
                ? CrossAxisAlignment.start
                : CrossAxisAlignment.end,
            children: [
              Text(
                value ?? '未知',
                textAlign: stack ? TextAlign.start : TextAlign.end,
                style: value == null ? caption : theme.textTheme.bodyMedium,
              ),
              if (value != null && source != null) Text(source, style: caption),
            ],
          );
          if (stack)
            return Column(
              crossAxisAlignment: CrossAxisAlignment.stretch,
              children: [
                Text(label, style: theme.textTheme.titleSmall),
                info,
              ],
            );
          return Row(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Expanded(flex: 4, child: Text(label)),
              const SizedBox(width: 8),
              Expanded(flex: 6, child: info),
            ],
          );
        },
      ),
    );
  }
}
