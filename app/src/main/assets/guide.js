(function () {
  'use strict';
  const sections = [
    {key: 'formulas', name: '选股公式', source: 'TradeGuideFormulas'},
    {key: 'indicators', name: '交易指标', source: 'TradeGuideIndicators'},
    {key: 'trading', name: '交易规则', source: 'TradeGuideTrading'},
    {key: 'software', name: '软件参考', source: 'TradeGuideSoftware'}
  ];
  const id = name => document.getElementById(name);
  const search = id('guideSearch');
  const entries = id('guideEntries');
  const status = id('guideStatus');
  const retry = id('guideRetry');
  const tabs = Array.from(id('guideTabs').querySelectorAll('button'));
  let selected = sections[0].key;
  let loading;
  let ready = false;

  function normalize(value) {
    return value.normalize('NFKC').toLowerCase().trim();
  }

  function add(parent, tag, text) {
    const element = document.createElement(tag);
    element.textContent = text;
    parent.appendChild(element);
    return element;
  }

  function entryCard(item) {
    const card = document.createElement('details');
    card.className = 'card guide-entry';
    const summary = document.createElement('summary');
    card.appendChild(summary);
    add(summary, 'strong', item.title);
    add(summary, 'small', item.use);
    const list = document.createElement('ul');
    item.details.forEach(line => add(list, 'li', line));
    card.appendChild(list);
    if (item.sources && typeof window.AndroidHost?.openGuideSource === 'function') {
      const links = document.createElement('div');
      links.className = 'guide-sources';
      for (const [key, label] of item.sources) {
        const link = add(links, 'button', label + ' ↗');
        link.type = 'button';
        link.className = 'back';
        link.addEventListener('click', () => window.AndroidHost.openGuideSource(key));
      }
      card.appendChild(links);
    }
    return card;
  }

  function render() {
    const query = normalize(search.value);
    const words = query ? query.split(/\s+/) : [];
    tabs.forEach(tab => tab.setAttribute('aria-pressed', String(!query && tab.dataset.guide === selected)));
    if (!ready || id('guidePage').hidden) return;
    const content = document.createDocumentFragment();
    let count = 0;
    for (const section of sections) {
      if (!query && selected !== section.key) continue;
      const matches = section.items.filter(item => words.every(word => item.searchText.includes(word)));
      if (query && matches.length) add(content, 'h2', section.name);
      for (const item of matches) content.appendChild(entryCard(item));
      count += matches.length;
    }
    entries.textContent = '';
    entries.appendChild(content);
    status.textContent = count ? (query ? '找到 ' : '共 ') + count + ' 项' : '没有匹配项，试试更短的关键词。';
  }

  function load(section) {
    if (section.items) return Promise.resolve();
    return new Promise((resolve, reject) => {
      const script = document.createElement('script');
      script.src = 'guide-' + section.key + '.js';
      script.onload = () => {
        const rows = window[section.source];
        if (!Array.isArray(rows) || !rows.length) { reject(); return; }
        section.items = rows.map(item => ({
          ...item,
          searchText: normalize([section.name, item.title, item.use, ...item.details, item.terms || ''].join(' '))
        }));
        resolve();
      };
      script.onerror = () => { script.remove(); reject(); };
      document.head.appendChild(script);
    });
  }

  function show() {
    retry.hidden = true;
    if (ready) { render(); return Promise.resolve(); }
    if (!loading) {
      status.textContent = '正在读取本机手册…';
      // Wait for every local file to settle so retry only reads the missing files.
      loading = Promise.all(sections.map(section => load(section).then(() => true, () => false)))
        .then(results => {
          loading = null;
          ready = results.every(Boolean);
          if (id('guidePage').hidden) return;
          if (ready) render();
          else {
            status.textContent = '本机手册读取失败。';
            retry.hidden = false;
          }
        });
    }
    return loading;
  }

  tabs.forEach(tab => tab.addEventListener('click', () => {
    selected = tab.dataset.guide;
    search.value = '';
    render();
  }));
  search.addEventListener('input', render);
  retry.addEventListener('click', show);
  window.TradeGuide = {open() {
    selected = sections[0].key;
    search.value = '';
    render();
    return show();
  }};
}());
