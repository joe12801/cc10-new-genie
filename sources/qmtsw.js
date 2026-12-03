// 全民听书网 www.qmtsw.com —— 和乐听吧/米听书/囧贼是同一套站程序：
//   列表 .row3.row-b > li（首页 .row1），详情 .ul-36 分集，播放页 var now="音频地址"。
// 实测 2026-12-04：首页/分类/详情/播放页都通，音频是 xmcdn 的 m4a（喜马拉雅 CDN）。
// 搜索开了「系统安全验证」：在搜索页点该源旁的「验证」输一次验证码，之后就能搜。
(function () {
  var SITE = 'https://www.qmtsw.com/';
  var CATS = [
    ['玄幻', 1], ['言情', 2], ['都市', 3], ['恐怖', 4], ['惊悚', 5], ['推理', 6],
    ['武侠', 7], ['历史', 8], ['军事', 9], ['穿越', 10], ['科幻', 11], ['网游', 12],
    ['评书', 13], ['戏曲', 14], ['笑话', 15], ['儿童', 16], ['财经', 17], ['广播', 18],
    ['诗歌', 19], ['文学', 20], ['粤语', 21], ['经典', 22], ['相声小品', 23], ['百家讲坛', 24]
  ];

  function doc(host, url) { return Shun.getDoc(host, url, true); }
  function num(text) { var m = /(\d+)/.exec(String(text || '')); return m ? Number(m[1]) : 0; }
  function clean(s) { return String(s || '').replace(/\s+/g, ' ').trim(); }

  function parseBooks(items) {
    var books = [];
    items.forEach(function (li) {
      var a = li.first('.style-img.clearfix > section > h2 > a');
      if (!a.exists()) return;
      var title = clean(a.text());
      if (!title) return;
      books.push({
        coverUrl: li.first('.style-img.clearfix > .img-80.fl.mr15 > span > img').absUrl('src'),
        bookUrl: a.absUrl('href'),
        title: title,
        author: clean(li.first('.style-img.clearfix > section > h2 > span').text()),
        intro: clean(li.first('.style-img.clearfix > section > .f-gray.mb10.f-12').text())
      });
    });
    return books;
  }

  function booksOf(d, selector) { return parseBooks(d.select(selector)); }

  function pages(d, page) {
    var bar = d.first('.pagebar.ta-c.mb15 > span');
    var current = num(bar.first('.page.now-page').text()) || page;
    var last = Shun.findByText(bar, 'a', '尾页').absUrl('href');
    var total = num((/-(\d+)\.html$/.exec(last) || [0, 0])[1]) || num((/[?&]page=(\d+)/.exec(last) || [0, 0])[1]) || current;
    return {
      currentPage: current, totalPage: Math.max(total, current),
      nextUrl: Shun.findByText(bar, 'a', '››').absUrl('href') || null
    };
  }

  registerSource({
    id: '2f7c1a6b93e04f2e8d5c41ab7d0e6a13',
    name: '全民听书网',
    url: SITE,
    group: '听书',
    description: '玄幻、言情、都市、评书、相声小品、百家讲坛等 24 个分类。\n搜索需要人机验证：在搜索页点该源旁的「验证」，完成后会自动重新搜索。',
    coverHeaders: Shun.coverReferer(Shun.hostOf(SITE), SITE),

    searchVerificationUrl: function (keywords) { return SITE + 'search.php?searchword=' + Shun.enc(keywords); },
    searchVerificationDesktop: true,
    searchDelaySeconds: 6,      // 网站限制两次搜索的间隔

    // 验证页里已经能看到结果时直接用，省掉第二次受限的搜索
    searchVerificationResult: function (html, url, keywords) {
      if (url.indexOf(SITE) !== 0) return null;
      var d = this.host.parseHtml(html, url);
      var books = booksOf(d, '.row3.row-b > li');
      if (!books.length) return null;
      var last = Shun.findByText(d.first('.pagebar.ta-c.mb15 > span'), 'a', '尾页');
      return { verified: true, books: books, totalPage: num((/[?&]page=(\d+)/.exec(last.absUrl('href')) || [0, 1])[1]) };
    },

    search: function (keywords, page) {
      var url = SITE + 'search.php?page=' + page + '&searchword=' + Shun.enc(keywords) + '&searchtype=';
      var d = doc(this.host, url);
      var last = Shun.findByText(d.first('.pagebar.ta-c.mb15 > span'), 'a', '尾页');
      return {
        books: booksOf(d, '.row3.row-b > li'),
        totalPage: num((/[?&]page=(\d+)/.exec(last.absUrl('href')) || [0, page])[1])
      };
    },

    categoryMenus: function () {
      return [{
        title: '有声小说',
        tabs: CATS.map(function (c) { return { title: c[0], url: SITE + 'book/' + c[1] + '.html' }; })
      }];
    },

    categoryPage: function (url) {
      var d = doc(this.host, url);
      var p = pages(d, 1);
      return {
        books: booksOf(d, '.row3.row-b > li'),
        currentPage: p.currentPage, totalPage: p.totalPage, nextUrl: p.nextUrl
      };
    },

    bookDetail: function (bookUrl, loadEpisodes) {
      var d = doc(this.host, bookUrl);
      var head = d.first('.style-img.clearfix.pd10 > section');
      var result = {
        title: clean(d.first('h1').text()),
        coverUrl: d.first('.style-img.clearfix.pd10 > .img-100 img').absUrl('src'),
        intro: '', author: '', artist: '', episodes: []
      };
      // 简介是 section 里最长的一段；短的是「xx作者：xx，由xx播音」和状态行
      head.select('p').forEach(function (p) {
        var text = clean(p.text());
        if (text.length > result.intro.length && text.indexOf('作者：') < 0) result.intro = text;
        var m = /作者[：:]\s*([^，,。]+)/.exec(text);
        if (m && !result.author) result.author = m[1].trim();
        m = /(?:由)?([^，,。]+)播音/.exec(text);
        if (m && !result.artist) result.artist = m[1].trim();
      });
      if (!loadEpisodes) return result;
      result.episodes = d.select('.ul-36.clearfix li a').map(function (a) {
        return { title: clean(a.text()), url: a.absUrl('href') };
      });
      if (!result.episodes.length) throw new Error('这本书暂时没有可播放的分集');
      return result;
    },

    audio: function (url) { return Shun.varNowAudio(this.host, url, true); },
    audioHeaders: function () { return { Referer: SITE }; }
  });
})();
