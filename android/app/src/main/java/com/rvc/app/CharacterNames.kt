/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import java.util.Locale

/** 只答「这几个字是不是真人的名字」，答不出是谁、有什么音色。 */
internal interface RealNames {
    /** [text]（小写）从 [at] 起写着的是真人的中文名时，占几个字；不是为 0。 */
    fun realAt(text: String, at: Int): Int

    /** 这个英文写法（只留字母和数字）是不是真人。[alone] 是整句只有它。 */
    fun isReal(latin: String, alone: Boolean): Boolean
}

/**
 * 常见角色的中文名和出处（纯 JVM，全在本地，不联网）。只管怎么显示：不推荐谁，不带任何仓库和作者，也不改文件名和装好以后的名字。
 *
 * 收的是虚构角色和虚拟主播；真人歌手只在原来的英文名旁边写上中文名、标明是真人，不帮着搜。宁可认不出，不能认错：
 * 单独一个英文名要整个名字对得上才算；容易和别人撞名的（写作 `?amber`）还要在文件夹名或仓库名里看到它的出处。
 * 连名带姓的（写作 `raiden shogun`）前后有别的字也认，名和姓倒过来写也认。
 * 本来就写着中文的，四个字以上直接认；「女士」「爱丽丝」这种谁都能叫，也要看到出处。字数多、但别处也常见的写作 `?堂吉诃德`。
 */
internal object CharacterNames : RealNames {
    /** 认出来的一个角色：中文名、出自哪里。 */
    data class Known(val chinese: String, val work: String)

    private class Entry(val known: Known, val key: String, val full: Boolean, val risky: Boolean)

    /** 一部作品：显示的出处、在名字里会怎么写、里面的角色。[asks] 为 false：打中文名去搜时原样去搜，不换成英文写法。 */
    private class Work(val label: String, val names: List<String>, val cast: String, val asks: Boolean)

    private fun work(label: String, names: String, cast: String = "", asks: Boolean = true) = Work(label, names.split(','), cast, asks)

    private val WORKS = listOf(
        work(
            "原神", "genshin impact,genshin,原神",
            "胡桃=hu tao,hutao|甘雨=ganyu|神里绫华=ayaka,kamisato ayaka|神里绫人=ayato,kamisato ayato|迪卢克=diluc|优菈=eula|菲谢尔=fischl|芙宁娜=furina|芙卡洛斯=focalors|" +
                "雷电将军=raiden,raiden shogun,raiden ei|纳西妲=nahida|可莉=klee|刻晴=keqing|申鹤=shenhe|夜兰=yelan|八重神子=yae miko|钟离=zhongli|温迪=venti|魈=?xiao|" +
                "达达利亚=childe,tartaglia|枫原万叶=kaedehara kazuha,kazuha|宵宫=yoimiya|珊瑚宫心海=sangonomiya kokomi,kokomi|荒泷一斗=arataki itto,itto|五郎=?gorou|" +
                "九条裟罗=kujou sara,?sara|久岐忍=kuki shinobu,?shinobu,?kuki|早柚=?sayu|托马=?thoma|鹿野院平藏=shikanoin heizou,heizou|妮露=nilou|赛诺=cyno|提纳里=tighnari|" +
                "艾尔海森=alhaitham,alhaitam|大慈树王=greater lord rukkhadevata,rukkhadevata|卡维=kaveh|迪希雅=dehya|莱依拉=?layla|坎蒂丝=?candace|珐露珊=faruzan|柯莱=collei|多莉=?dori|散兵=scaramouche|流浪者=?wanderer|七七=?qiqi|" +
                "迪奥娜=?diona|香菱=xiangling|行秋=xingqiu|重云=chongyun|北斗=beidou|凝光=ningguang|烟绯=yanfei|云堇=?yun jin,?yunjin|瑶瑶=?yaoyao|白术=baizhu|莫娜=?mona|琴=?jean|" +
                "丽莎=?lisa|芭芭拉=?barbara|安柏=?amber|凯亚=kaeya|诺艾尔=?noelle|班尼特=?bennett|雷泽=?razor|砂糖=?sucrose|阿贝多=?albedo|罗莎莉亚=?rosaria|辛焱=xinyan|荧=lumine|" +
                "空=?aether|派蒙=paimon|林尼=lyney|琳妮特=?lynette|菲米尼=freminet|那维莱特=neuvillette|莱欧斯利=wriothesley|娜维娅=?navia|克洛琳德=clorinde|阿蕾奇诺=arlecchino|" +
                "夏洛蒂=?charlotte|千织=chiori|夏沃蕾=chevreuse|希格雯=sigewinne|艾梅莉埃=?emilie|闲云=xianyun|嘉明=?gaming|玛拉妮=mualani|基尼奇=kinich|卡齐娜=?kachina|希诺宁=xilonen|" +
                "玛薇卡=mavuika|茜特菈莉=citlali|恰斯卡=chasca|欧洛伦=ororon|伊安珊=iansan|瓦雷莎=varesa|爱可菲=?escoffier|丝柯克=skirk|哥伦比娅=?columbina|戴因斯雷布=dainsleif|" +
                "女士=la signora,?signora|绮良良=?kirara|米卡=?mika|赛索斯=sethos|蓝砚=?lan yan,?lanyan|" +
                "萍姥姥=madam ping|迪娜泽黛=dunyarzad|九条镰治=kujou kamaji|伊迪娅=idya|佐西摩斯=?zosimos",
        ),
        work(
            "崩坏：星穹铁道", "honkai star rail,star rail,hsr,星穹铁道,崩铁,星铁",
            "三月七=march 7th,march7th,?march 7|丹恒=dan heng,danheng|姬子=?himeko|瓦尔特=?welt|卡芙卡=?kafka|刃=?blade|银狼=silver wolf|布洛妮娅=?bronya|希儿=?seele|杰帕德=gepard|" +
                "希露瓦=?serval|娜塔莎=?natasha|佩拉=?pela|克拉拉=?clara|史瓦罗=svarog|桑博=?sampo|虎克=?hook|卢卡=?luka|玲可=?lynx|托帕=?topaz|景元=jing yuan,jingyuan|彦卿=yanqing|" +
                "符玄=fu xuan,fuxuan|青雀=qingque|素裳=sushang|停云=tingyun|白露=bailu|罗刹=luocha|驭空=yukong|镜流=jingliu|桂乃芬=guinaifen|藿藿=huohuo|寒鸦=?hanya|雪衣=?xueyi|" +
                "黑天鹅=?black swan|花火=?sparkle|黄泉=?acheron|砂金=aventurine|阮·梅=ruan mei,ruanmei|真理医生=dr ratio,?ratio|银枝=argenti|米沙=?misha|加拉赫=?gallagher|知更鸟=?robin|" +
                "星期日=?sunday|波提欧=boothill|流萤=?firefly|翡翠=?jade|云璃=yunli|椒丘=jiaoqiu|飞霄=feixiao|灵砂=lingsha|乱破=?rappa|黑塔=the herta,herta|艾丝妲=?asta|阿兰=?arlan|" +
                "帕姆=pom pom|阿格莱雅=aglaea|缇宝=tribbie|万敌=mydei|遐蝶=castorice|那刻夏=anaxa|风堇=hyacine|赛飞儿=?cipher|白厄=phainon|昔涟=?cyrene|忘归人=?fugue|真珠=?pearl|刻律德菈=cerydra|大丽花=?the dahlia,?dahlia|海瑟音=hysilens|长夜月=?evernight|爻光=?yao guang|" +
                "?可可利亚=?cocolia|托帕&账账=topaz numby|钟表小子=clockie|开拓者（女）=?stelle|开拓者（男）=caelus",
        ),
        work(
            "崩坏3", "honkai impact 3rd,honkai impact,hi3,崩坏3,崩坏三",
            "琪亚娜=kiana kaslana,?kiana|雷电芽衣=raiden mei|布洛妮娅=bronya zaychik,?bronya|德丽莎=theresa apocalypse,?theresa|符华=fu hua,fuhua|爱莉希雅=elysia|丽塔=?rita|幽兰黛尔=durandal|" +
                "希儿=seele vollerei,?seele|姬子=murata himeko,?himeko|帕朵菲莉丝=pardofelis|阿波尼亚=aponia|伊甸=?eden|维尔薇=vill v|梅比乌斯=?mobius|格蕾修=griseo|卡萝尔=carole pepper,?carole|" +
                "芽衣=?mei",
        ),
        work(
            "鸣潮", "wuthering waves,wuthering,wuwa,鸣潮",
            "今汐=jinhsi|长离=changli|吟霖=yinlin|椿=camellya|守岸人=shorekeeper|忌炎=jiyan|卡卡罗=calcharo|维里奈=verina|安可=?encore|丹瑾=danjin|炽霞=chixia|秧秧=?yangyang|白芷=?baizhi|" +
                "散华=?sanhua|鉴心=?jianxin|凌阳=?lingyang|秋水=?aalto|莫特斐=mortefi|桃祈=taoqi|渊武=?yuanwu|折枝=zhezhi|相里要=xiangli yao|釉瑚=?youhu|灯灯=?lumi|珂莱塔=?carlotta|" +
                "洛可可=?roccia|菲比=?phoebe|布兰特=?brant|坎特蕾拉=?cantarella|赞妮=?zani|卡提希娅=cartethyia|夏空=ciaccona|漂泊者=?rover|露帕=?lupa|弗洛洛=phrolova",
        ),
        work(
            "绝区零", "zenless zone zero,zenless,zzz,绝区零",
            "艾莲=ellen joe,?ellen|星见雅=hoshimi miyabi,?miyabi|妮可=nicole demara,?nicole|安比=anby demara,?anby|比利=billy kid,?billy|猫又=?nekomata|珂蕾妲=koleda belobog,?koleda|" +
                "格莉丝=?grace howard,?grace|莱卡恩=von lycaon,?lycaon|丽娜=?rina|可琳=?corin|朱鸢=zhu yuan,zhuyuan|青衣=qingyi|简=?jane doe|赛斯=?seth|柏妮思=burnice|凯撒=?caesar|露西=?lucy|" +
                "派派=?piper|11号=soldier 11|月城柳=tsukishiro yanagi,?yanagi|浅羽悠真=asaba harumasa,harumasa|莱特=?lighter|耀嘉音=astra yao|伊芙琳=?evelyn|薇薇安=?vivian|铃=?belle|哲=?wise|仪玄=yixuan|扳机=?trigger|雨果=hugo vlad,?hugo|波可娜=?pulchra",
        ),
        work(
            "蔚蓝档案", "blue archive,蔚蓝档案,碧蓝档案",
            "砂狼白子=sunaookami shiroko,shiroko|小鸟游星野=takanashi hoshino,?hoshino|黑见芹香=kuromi serika,?serika|奥空绫音=okusora ayane,?ayane|阿罗娜=arona|普拉娜=?plana|" +
                "天童爱丽丝=tendou aris,tendou arisu,tendou alice,?aris,?arisu,?alice|才羽桃井=saiba momoi,?momoi|才羽绿=saiba midori,?midori|花冈柚子=hanaoka yuzu,?yuzu|早濑优香=hayase yuuka,?yuuka|" +
                "生盐诺亚=ushio noa,?noa|空崎日奈=sorasaki hina,?hina|天雨亚子=amau ako,?ako|银镜伊织=shiromi iori,?iori|火宫千夏=hinomiya chinatsu,?chinatsu|陆八魔阿露=rikuhachima aru,?aru|" +
                "浅黄睦月=asagi mutsuki,?mutsuki|鬼方佳代子=onikata kayoko,?kayoko|伊草遥=igusa haruka,?haruka|圣园未花=misono mika,?mika|桐藤渚=kirifuji nagisa,?nagisa|百合园圣娅=yurizono seia,?seia|" +
                "阿慈谷日富美=ajitani hifumi,?hifumi|下江小春=shimoe koharu,?koharu|白洲梓=shirasu azusa,?azusa|浦和花子=urawa hanako,?hanako|飞鸟马时=asuma toki,?toki|" +
                "一之濑明日奈=ichinose asuna,?asuna|角楯花凛=kakudate karin,?karin|美甘尼禄=mikamo neru,?neru|室笠朱音=murokasa akane,?akane|狐坂若藻=kosaka wakamo,wakamo|久田泉奈=kuda izuna,?izuna|" +
                "春原瞬=sunohara shun,?shun|龙华妃咲=ryuuge kisaki,?kisaki|锭前纱织=joumae saori,?saori|秤亚津子=hakari atsuko,?atsuko|戒野美咲=imashino misaki,?misaki|槌永日和=tsuchinaga hiyori,?hiyori|" +
                "空井咲=sorai saki|黑崎小雪=kurosaki koyuki|真白=?mashiro|一花=?ichika|芹娜=?serina",
        ),
        work(
            "Hololive 虚拟主播", "hololive,holo en,holo jp,holoen,holojp,holomyth",
            "噶呜·古拉（鲨鲨）=gawr gura,gura|森美声=mori calliope,calliope|小鸟游琪亚拉=takanashi kiara,?kiara|一伊那尔栖=ninomae inanis,ninomae ina'nis,?inanis,?ina|" +
                "阿米莉亚·华生=watson amelia,?amelia,?ame|七诗无铭=nanashi mumei,mumei|古石碧珠=koseki bijou,?bijou|时乃空=tokino sora,?sora|萝卜子=robocosan,roboco|樱巫女=sakura miko,?miko|" +
                "星街彗星=hoshimachi suisei,suisei|白上吹雪=shirakami fubuki,?fubuki|夏色祭=natsuiro matsuri,?matsuri|赤井心=akai haato,?haato|亚绮·罗森塔尔=aki rosenthal|凑阿库娅=minato aqua,?aqua|" +
                "紫咲诗音=murasaki shion,?shion|百鬼绫目=nakiri ayame,?ayame|愈月巧可=yuzuki choco,?choco|大空昴=oozora subaru,?subaru|大神澪=ookami mio,?mio|猫又小粥=nekomata okayu,?okayu|" +
                "戌神沁音=inugami korone,korone|兔田佩克拉=usada pekora,pekora|不知火芙蕾雅=shiranui flare,?flare|白银诺艾尔=shirogane noel,?noel|宝钟玛琳=houshou marine,?marine|" +
                "润羽露西娅=uruha rushia,rushia|天音彼方=amane kanata,?kanata|角卷绵芽=tsunomaki watame,watame|常暗永远=tokoyami towa,?towa|姬森璐娜=himemori luna,?luna|雪花菈米=yukihana lamy,?lamy|" +
                "桃铃音音=momosuzu nene,?nene|狮白牡丹=shishiro botan,?botan|尾丸波尔卡=omaru polka,?polka|拉普拉斯·暗黑=la+ darknesss,laplus darknesss,laplus darkness,laplus|" +
                "鹰岭琉依=takane lui,?lui|博衣小夜璃=hakui koyori,?koyori|沙花叉克萝耶=sakamata chloe,?chloe|风真伊吕波=kazama iroha,?iroha|" +
                "火威青=hiodoshi ao|音乃濑奏=otonose kanade,?kanade|一条莉莉华=ichijou ririka,ichijo ririka,?ririka|儒乌风亭螺钿=juufuutei raden,?raden|" +
                "?伊丽莎白=elizabeth rose bloodflame|?塞西莉亚=cecilia immergreen|拉奥拉=raora panthera,raora|" +
                "阿兹琪=azki",
        ),
        work("虚拟主播", "vtuber", "绊爱=kizuna ai,kizunaai"),
        work(
            "彩虹社虚拟主播", "nijisanji,彩虹社",
            "月之美兔=tsukino mito|樋口枫=higuchi kaede|静凛=shizuka rin|本间向日葵=honma himawari|笹木咲=sasaki saku|莉泽·赫露艾斯塔=lize helesta|安洁·卡特莉娜=ange katrina|戌亥床=inui toko|" +
                "星川莎拉=hoshikawa sara|葛叶=?kuzuha|叶=?kanae",
        ),
        work("A-SOUL 虚拟主播", "asoul", "嘉然=?diana|向晚=?ava|贝拉=?bella|珈乐=?carol|乃琳=?eileen"),
        work(
            "虚拟歌手", "vocaloid",
            "初音未来=hatsune miku,miku|镜音铃=kagamine rin|镜音连=kagamine len|巡音流歌=megurine luka|洛天依=luo tianyi,luotianyi|言和=?yanhe|重音Teto=kasane teto,teto",
        ),
        work(
            "赛马娘", "uma musume,赛马娘",
            "特别周=special week|无声铃鹿=silence suzuka|东海帝皇=tokai teio|目白麦昆=mejiro mcqueen|黄金船=gold ship,goldship|大和赤骥=daiwa scarlet|伏特加=?vodka|小栗帽=oguri cap|" +
                "玉藻十字=tamamo cross|米浴=rice shower|爱丽速子=agnes tachyon|曼城茶座=manhattan cafe|鲁道夫象征=symboli rudolf|丸善斯基=maruzensky|草上飞=grass wonder|神鹰=el condor pasa|" +
                "春乌拉拉=haru urara|北部玄驹=kitasan black|里见光钻=satono diamond|双涡轮=twin turbo|优秀素质=nice nature|美浦波旁=mihono bourbon|待兼诗歌剧=matikanetannhauser|" +
                "待兼福来=matikanefukukitaru|真机伶=curren chan|目白赖恩=mejiro ryan|目白多伯=mejiro dober|目白善信=mejiro palmer|目白光明=mejiro bright|" +
                "黄金城=?gold city|樱花进王=sakura bakushin o,bakushin o|樱花桂冠=sakura laurel|成田白仁=narita brian|成田路=narita top road|好歌剧=t m opera o,?opera o|名将怒涛=meisho doto|" +
                "爱慕织姬=admire vega|空中神宫=air shakur|吉兆=symboli kris s,symboli kriss s|天狼星象征=sirius symboli",
        ),
        work(
            "BanG Dream", "bang dream,bandori,mygo,ave mujica",
            "户山香澄=toyama kasumi|花园多惠=hanazono tae|牛込里美=ushigome rimi|山吹沙绫=yamabuki saaya|市谷有咲=ichigaya arisa|美竹兰=mitake ran|青叶摩卡=aoba moca|上原绯玛丽=uehara himari|" +
                "宇田川巴=udagawa tomoe|羽泽鸫=hazawa tsugumi|凑友希那=minato yukina|冰川纱夜=hikawa sayo|冰川日菜=hikawa hina|今井莉莎=imai lisa|宇田川亚子=udagawa ako|白金燐子=shirokane rinko|" +
                "弦卷心=tsurumaki kokoro|高松灯=takamatsu tomori,?tomori|千早爱音=chihaya anon,?anon|要乐奈=kaname raana,?raana|长崎爽世=nagasaki soyo,?soyo|椎名立希=shiina taki,?taki|" +
                "丰川祥子=togawa sakiko,?sakiko|若叶睦=wakaba mutsumi,?mutsumi|三角初华=misumi uika,?uika|八幡海铃=yahata umiri,?umiri|祐天寺若麦=yutenji nyamu,?nyamu",
        ),
        work(
            "LoveLive!", "love live,aqours,nijigasaki",
            "高坂穗乃果=kosaka honoka,kousaka honoka,?honoka|南小鸟=minami kotori,?kotori|园田海未=sonoda umi,?umi|西木野真姬=nishikino maki,?maki|矢泽妮可=yazawa nico,?nico|星空凛=hoshizora rin|" +
                "小泉花阳=koizumi hanayo,?hanayo|绚濑绘里=ayase eli,?eli|东条希=tojo nozomi,toujou nozomi,?nozomi|高海千歌=takami chika|樱内梨子=sakurauchi riko|渡边曜=watanabe you|" +
                "津岛善子=tsushima yoshiko|国木田花丸=kunikida hanamaru|黑泽露比=kurosawa ruby|黑泽黛雅=kurosawa dia|松浦果南=matsuura kanan|小原鞠莉=ohara mari|上原步梦=uehara ayumu|" +
                "中须霞=nakasu kasumi|樱坂雫=osaka shizuku|优木雪菜=yuki setsuna|天王寺璃奈=tennoji rina|朝香果林=asaka karin",
        ),
        work("从零开始的异世界生活", "re zero,rezero", "雷姆=rem|拉姆=?ram|爱蜜莉雅=?emilia|碧翠丝=?beatrice|菜月昴=natsuki subaru|艾姬多娜=?echidna"),
        work("葬送的芙莉莲", "sousou no frieren,frieren", "芙莉莲=frieren|菲伦=?fern|修塔尔克=?stark|辛美尔=?himmel|海塔=?heiter|艾泽=?eisen|阿乌拉=?aura|赛丽艾=?serie|弗拉梅=?flamme|赞因=?sein|尤贝尔=?ubel,?uebel"),
        work("孤独摇滚！", "bocchi the rock,bocchi", "后藤一里=gotoh hitori,goto hitori,bocchi|伊地知虹夏=ijichi nijika,?nijika|山田凉=yamada ryo|喜多郁代=kita ikuyo|广井菊里=hiroi kikuri,?kikuri"),
        work("间谍过家家", "spy x family,spyxfamily", "阿尼亚=anya forger,?anya|约尔=yor forger,?yor|劳埃德=loid forger,?loid|尤里=yuri briar,?yuri|弗兰基=franky franklin|贝琪=becky blackbell|达米安=damian desmond|亨利·韩德森=henry henderson|菲奥娜=fiona frost"),
        work(
            "咒术回战", "jujutsu kaisen,jjk",
            "五条悟=gojo satoru,gojou satoru,?gojo|虎杖悠仁=itadori yuji,itadori yuuji,?itadori|伏黑惠=fushiguro megumi|钉崎野蔷薇=kugisaki nobara,?nobara|宿傩=ryomen sukuna,sukuna|夏油杰=geto suguru|七海建人=nanami kento|" +
                "乙骨忧太=okkotsu yuta,okkotsu yuuta,okkotsu,?yuta|禅院真希=zenin maki,?maki|狗卷棘=inumaki toge,inumaki|熊猫=?panda|家入硝子=ieiri shoko|冥冥=?mei mei|东堂葵=todo aoi|加茂宪纪=kamo noritoshi|" +
                "三轮霞=miwa kasumi|庵歌姬=iori utahime|漏瑚=?jogo|花御=?hanami|真人=?mahito|陀艮=?dagon|伏黑甚尔=fushiguro toji,?toji",
        ),
        work(
            "鬼灭之刃", "demon slayer,kimetsu no yaiba,kimetsu",
            "灶门炭治郎=kamado tanjiro,tanjiro|灶门祢豆子=kamado nezuko,nezuko|我妻善逸=agatsuma zenitsu,zenitsu|嘴平伊之助=hashibira inosuke,inosuke|蝴蝶忍=kocho shinobu,?shinobu|" +
                "炼狱杏寿郎=rengoku kyojuro,rengoku|鬼舞辻无惨=kibutsuji muzan,muzan|富冈义勇=tomioka giyu,?giyu|猗窝座=?akaza|" +
                "甘露寺蜜璃=kanroji mitsuri,mitsuri|时透无一郎=tokito muichiro,muichiro|宇髓天元=uzui tengen,?tengen|蝴蝶香奈惠=kocho kanae|栗花落香奈乎=tsuyuri kanao,?kanao|悲鸣屿行冥=himejima gyomei,gyomei|" +
                "不死川实弥=shinazugawa sanemi,sanemi|伊黑小芭内=iguro obanai,obanai|珠世=?tamayo|愈史郎=?yushiro|产屋敷耀哉=ubuyashiki kagaya|黑死牟=kokushibo|童磨=?douma|半天狗=hantengu|玉壶=gyokko",
        ),
        work("进击的巨人", "attack on titan,shingeki no kyojin", "艾伦=eren yeager,eren jaeger,?eren|三笠=mikasa ackerman,?mikasa|利威尔=levi ackerman,?levi|阿尔敏=armin arlert,?armin|埃尔文=erwin smith"),
        work("航海王", "one piece", "路飞=monkey d luffy,luffy|索隆=roronoa zoro,?zoro|娜美=?nami|山治=?sanji|罗宾=nico robin|乌索普=usopp|乔巴=tony tony chopper,?chopper|乌塔=?uta|" +
                "甚平=jinbe,jimbei|布鲁克=?brook|弗兰奇=?franky|波雅·汉库克=boa hancock,?hancock|特拉法尔加·罗=trafalgar law,trafalgar d law,?law|尤斯塔斯·基德=eustass kid|萨博=?sabo|波特卡斯·D·艾斯=portgas d ace,?ace|" +
                "蒙奇·D·龙=monkey d dragon|香克斯=?shanks|本·贝克曼=ben beckman|白胡子=?whitebeard|凯多=?kaido|夏洛特·玲玲=charlotte linlin,?big mom|大和=?yamato|" +
                "伊佐=?izou,?izo|菊之丞=kikunojo,?kiku|伊万科夫=emporio ivankov,ivankov|斯摩格=?smoker|战国=?sengoku"),
        work(
            "火影忍者", "naruto",
            "漩涡鸣人=uzumaki naruto,naruto|宇智波佐助=uchiha sasuke,sasuke|春野樱=haruno sakura|旗木卡卡西=hatake kakashi,kakashi|宇智波鼬=uchiha itachi,?itachi|日向雏田=hyuga hinata|宇智波斑=uchiha madara,?madara|我爱罗=gaara|" +
                "自来也=jiraiya|纲手=?tsunade|大蛇丸=orochimaru|宇智波带土=uchiha obito,?obito|宇智波止水=uchiha shisui|波风水门=namikaze minato,?minato|漩涡玖辛奈=uzumaki kushina|日向宁次=hyuga neji|" +
                "李洛克=rock lee|天天=?ten ten|犬冢牙=inuzuka kiba|油女志乃=aburame shino|山中井野=yamanaka ino|奈良鹿丸=nara shikamaru,shikamaru|秋道丁次=akimichi choji|夕日红=yuhi kurenai|" +
                "御手洗红豆=mitarashi anko|药师兜=yakushi kabuto,?kabuto",
        ),
        work("龙珠", "dragon ball,dragonball,dbz", "孙悟空=son goku,goku|贝吉塔=vegeta|弗利萨=frieza|孙悟饭=son gohan,?gohan|比克=?piccolo|布尔玛=?bulma|特兰克斯=?trunks|贝吉特=vegito|布罗利=broly|撒旦先生=mr satan,?hercule|沙鲁=?cell"),
        work("美少女战士", "sailor moon", "月野兔=tsukino usagi"),
        work("名侦探柯南", "detective conan,case closed", "江户川柯南=edogawa conan,?conan|灰原哀=haibara ai,?haibara|毛利兰=mouri ran|工藤新一=kudo shinichi|怪盗基德=kaito kid|安室透=amuro tooru,amuro toru|赤井秀一=akai shuichi|" +
                "毛利小五郎=mouri kogoro|铃木园子=?suzuki sonoko|服部平次=hattori heiji|远山和叶=toyama kazuha|目暮十三=megure juuzou,megure juzo|白鸟任三郎=shiratori ninzaburo|佐藤美和子=?sato miwako|高木涉=?takagi wataru|" +
                "吉田步美=?yoshida ayumi|圆谷光彦=tsuburaya mitsuhiko|小岛元太=?kojima genta|阿笠博士=agasa hiroshi"),
        work("哆啦A梦", "doraemon", "哆啦A梦=doraemon|大雄=nobita nobi,nobita|静香=?shizuka"),
        work("蜡笔小新", "crayon shin chan", "野原新之助=nohara shinnosuke,shin chan,shinchan"),
        work("宝可梦", "pokemon,宝可梦", "皮卡丘=pikachu|小智=ash ketchum"),
        work(
            "海绵宝宝", "spongebob squarepants,spongebob",
            "海绵宝宝=spongebob squarepants,spongebob|派大星=patrick star|章鱼哥=squidward tentacles,squidward|蟹老板=mr krabs,?krabs|痞老板=?plankton|珊迪=sandy cheeks|珍珠=pearl krabs|小蜗=gary the snail,?gary|泡芙老师=mrs puff|" +
                "拉里=larry the lobster,?larry|美人鱼战士=mermaid man|藤壶男孩=barnacle boy|?飞翔的荷兰人=?flying dutchman|海王=?king neptune|派奇=?patchy",
        ),
        work("辉夜大小姐想让我告白", "kaguya sama", "四宫辉夜=shinomiya kaguya|藤原千花=fujiwara chika"),
        work("我推的孩子", "oshi no ko", "星野爱=hoshino ai|星野阿库亚=hoshino aqua,aquamarine hoshino|星野露比=hoshino ruby|有马加奈=arima kana|黑川茜=kurokawa akane"),
        work("魔女之旅", "wandering witch,majo no tabitabi", "伊蕾娜=elaina"),
        work("刀剑神域", "sword art online", "亚丝娜=yuuki asuna,?asuna|桐人=kirito|诗乃=?sinon"),
        work("五等分的新娘", "quintessential quintuplets,gotoubun", "中野一花=nakano ichika|中野二乃=nakano nino|中野三玖=nakano miku|中野四叶=nakano yotsuba|中野五月=nakano itsuki"),
        work("电锯人", "chainsaw man", "玛奇玛=makima|电次=denji|帕瓦=?power|蕾塞=?reze|早川秋=hayakawa aki|姬野=?himeno|东山小红=higashiyama kobeni,kobeni|荒井=?arai|岸边=?kishibe|光熙=quanxi|波奇塔=pochita|三鹰朝=mitaka asa|夜=?yoru|吉田=?yoshida"),
        work("新世纪福音战士", "neon genesis evangelion,evangelion", "绫波丽=ayanami rei|明日香=asuka langley,?asuka|碇真嗣=ikari shinji|葛城美里=katsuragi misato|渚薰=nagisa kaworu"),
        work("轻音少女", "keion", "平泽唯=hirasawa yui|秋山澪=akiyama mio|田井中律=tainaka ritsu|琴吹紬=kotobuki tsumugi|中野梓=nakano azusa"),
        work(
            "Fate", "fate grand order,fate stay night,fate zero,fgo",
            "阿尔托莉雅=artoria pendragon,altria pendragon,artoria,?saber|远坂凛=tohsaka rin|间桐樱=matou sakura|卫宫士郎=emiya shirou|卫宫切嗣=emiya kiritsugu|吉尔伽美什=gilgamesh|伊莉雅=illyasviel,?illya|" +
                "玛修=mash kyrielight|阿斯托尔福=astolfo|埃列什基伽勒=ereshkigal|" +
                "贞德=jeanne d'arc,?jeanne|贞德Alter=jeanne d'arc alter,jeanne alter,jalter|斯卡哈=scathach|斯卡蒂=scathach skadi,?skadi|梅林=?merlin|恩奇都=?enkidu|伊什塔尔=?ishtar|玉藻前=tamamo no mae,?tamamo|" +
                "酒吞童子=shuten douji,?shuten|源赖光=minamoto no raikou,?raikou|冲田总司=?okita souji,?okita|织田信长=?oda nobunaga,?nobunaga|宫本武藏=?miyamoto musashi,?musashi|莫德雷德=?mordred|摩根=?morgan|" +
                "阿尔托莉雅·卡斯特=artoria caster,altria caster,?castoria|奥伯龙=?oberon|妖精骑士兰斯洛特=?melusine|芭万·希=baobhan sith,?baobhan|妖精骑士高文=?barghest|高扬斯卡娅=koyanskaya|" +
                "爱尔奎特=arcueid brunestud,arcueid|希耶尔=?ciel|两仪式=ryougi shiki,?shiki|浅上藤乃=asagami fujino|美杜莎=?medusa|戈耳工=?gorgon|喀耳刻=?circe|阿比盖尔=?abigail williams,?abigail|" +
                "库丘林=?cu chulainn|清姬=?kiyohime|安徒生=?andersen",
        ),
        work(
            "英雄联盟", "league of legends,英雄联盟",
            "金克丝=?jinx|阿狸=ahri|凯特琳=caitlyn|拉克丝=?lux|提莫=teemo|亚索=yasuo|永恩=?yone|劫=?zed|伊泽瑞尔=ezreal|卡特琳娜=?katarina|厄运小姐=?miss fortune|盖伦=?garen|德莱厄斯=?darius|" +
                "德莱文=draven|锤石=?thresh|萨勒芬妮=?seraphine|阿卡丽=?akali|伊芙琳=?evelynn|卡莎=?kaisa,?kai'sa|瑟提=?sett|派克=?pyke|莫德凯撒=mordekaiser|" +
                "蔚=?vi|阿萝拉=?aurora|亚托克斯=aatrox|安妮=?annie",
        ),
        work(
            "守望先锋", "overwatch",
            "猎空=?tracer|黑百合=widowmaker|天使=?mercy|源氏=?genji|半藏=hanzo|死神=?reaper|狂鼠=junkrat|温斯顿=?winston|雾子=?kiriko|黑影=?sombra|法老之鹰=pharah|安娜=?ana|" +
                "卡西迪=?cassidy,mccree|莱因哈特=?reinhardt|禅雅塔=zenyatta|布丽吉塔=?brigitte|艾什=?ashe|末日铁拳=doomfist|探奇=?venture|朱诺=?juno",
        ),
        work(
            "无畏契约", "valorant",
            "捷风=?jett|贤者=?sage|雷兹=?raze|芮娜=?reyna|奇乐=killjoy|蝰蛇=?viper|幽影=?omen|不死鸟=?phoenix|猎枭=?sova|零=?cypher|霓虹=?neon|尚勃勒=?chamber|暮蝶=?clove|盖可=?gekko|黑梦=?fade|" +
                "铁臂=?breach|铁锁=?iso",
        ),
        work(
            "明日方舟", "arknights,明日方舟",
            "阿米娅=amiya|德克萨斯=?texas|能天使=exusiai|斯卡蒂=?skadi|凯尔希=kal'tsit|陈=?chen|拉普兰德=lappland|银灰=silverash|史尔特尔=surtr|幽灵鲨=?specter|临光=nearl|煌=?blaze|泥岩=mudrock|" +
                "铃兰=?suzuran|普瑞赛斯=?priestess|可露希尔=?closure|缪尔赛思=muelsyse|令=?ling|夕=?dusk|年=?nian|" +
                "推进之王=?siege|风笛=?bagpipe|傀影=?phantom|温蒂=?weedy|早露=?rosa|迷迭香=rosmontis|山=?mountain|棘刺=?thorns|森蚺=eunectes|瑕光=blemishine|鞭刃=whislash|砾=?gravel|夜莺=?nightingale|" +
                "闪灵=?shining|星熊=?hoshiguma|塞雷娅=?saria|伊芙利特=?ifrit|艾雅法拉=eyjafjalla|安洁莉娜=?angelina|麦哲伦=magallan|黑=?schwarz|赫拉格=hellagur|莫斯提马=mostima|刻俄柏=ceobe|" +
                "澄闪=goldenglow|菲亚梅塔=fiammetta|号角=?horn|耀骑士临光=nearl the radiant knight|浊心斯卡蒂=skadi the corrupting heart|归溟幽灵鲨=specter the unchained|水月=?mizuki|艾丽妮=?irene|" +
                "流明=?lumen|黑键=ebenholz|鸿雪=pozemka,pozyomka",
        ),
        work("碧蓝航线", "azur lane,碧蓝航线", "贝尔法斯特=?belfast|赤城=?akagi|加贺=?kaga|大凤=taihou|爱宕=atago|企业=?enterprise|拉菲=?laffey|标枪=?javelin|绫波=?ayanami|信浓=?shinano|独角兽=?unicorn|光辉=?illustrious|胜利=?victorious|可畏=?formidable|欧根亲王=?prinz eugen|俾斯麦=?bismarck|提尔比茨=?tirpitz|胡德=?hood|威尔士亲王=?prince of wales|厌战=?warspite|" +
            "伊丽莎白女王=?queen elizabeth|天城=?amagi|土佐=?tosa|长门=?nagato|陆奥=?mutsu|金刚=?kongou|比叡=?hiei|雾岛=?kirishima|榛名=?haruna|翔鹤=?shoukaku|瑞鹤=?zuikaku|苍龙=?souryuu|飞龙=?hiryuu|" +
            "吹雪=?fubuki|时雨=?shigure|夕立=?yuudachi|岛风=?shimakaze|雪风=?yukikaze|大和=?yamato|武藏=?musashi|白龙=?hakuryuu|" +
                "?香格里拉=?shangri-la|甘古特=?gangut"),
        work("胜利女神：NIKKE", "goddess of victory nikke,nikke", "拉毗=?rapi|阿妮斯=?anis|尼恩=?neon|红莲=?scarlet|桃乐丝=?dorothy|白雪公主=?snow white|神罚=modernia|长发公主=?rapunzel|皇冠=?crown|红帽=?red hood|灰姑娘=?cinderella"),
        work(
            "东方Project", "touhou",
            "博丽灵梦=hakurei reimu,reimu|雾雨魔理沙=kirisame marisa,?marisa|琪露诺=cirno|芙兰朵露=flandre scarlet,flandre|蕾米莉亚=remilia scarlet,remilia|十六夜咲夜=izayoi sakuya,?sakuya|" +
                "帕秋莉=patchouli knowledge,?patchouli|魂魄妖梦=konpaku youmu,youmu|西行寺幽幽子=saigyouji yuyuko,yuyuko|八云紫=yakumo yukari|古明地恋=komeiji koishi,koishi|古明地觉=komeiji satori,?satori|" +
                "射命丸文=shameimaru aya|东风谷早苗=kochiya sanae|" +
                "红美铃=?hong meiling,?meiling|小恶魔=koakuma|蕾蒂=letty whiterock|橙=?chen|爱丽丝·玛格特罗依德=alice margatroid,?alice|莉莉卡=lyrica prismriver|梅露兰=merlin prismriver|露娜萨=lunasa prismriver|" +
                "伊吹萃香=ibuki suika,?suika|星熊勇仪=hoshiguma yuugi|永江衣玖=nagae iku|比那名居天子=hinanawi tenshi|八坂神奈子=yasaka kanako|洩矢诹访子=moriya suwako|琪斯美=kisume|黑谷山女=kurodani yamame|" +
                "水桥帕露西=mizuhashi parsee|火焰猫燐=kaenbyou rin|灵乌路空=reiuji utsuho|娜兹玲=nazrin|多多良小伞=tatara kogasa|云居一轮=kumoi ichirin|寅丸星=toramaru shou|圣白莲=hijiri byakuren|" +
                "封兽鵺=houjuu nue|幽谷响子=kasodani kyouko|宫古芳香=miyako yoshika|霍青娥=kaku seiga|苏我屠自古=soga no tojiko|物部布都=mononobe no futo|" +
                "八意永琳=eirin yagokoro,eirin|坂田合欢乃=nemuno sakata",
        ),
        work(
            "索尼克", "sonic the hedgehog,sonic",
            "索尼克=sonic the hedgehog,sonic|夏特=shadow the hedgehog,?shadow|塔尔斯=?tails|纳克鲁斯=?knuckles|艾咪=amy rose|蛋头博士=dr eggman,eggman|露姬=rouge the bat,?rouge|克莉姆=cream the rabbit,?cream|比格=big the cat,?big|金属索尼克=?metal sonic|" +
                "希弗尔=silver the hedgehog,?silver|布蕾兹=blaze the cat|蒂卡尔=?tikal|卡欧斯=?chaos|玛丽亚=maria robotnik,?maria|杰拉德=gerald robotnik|无限=?infinite|查欧=?chao|瑟吉=surge the tenrec,?surge|基特=kit the fennec|麦蒂=mighty the armadillo|" +
                "雷=ray the flying squirrel|方=fang the hunter,?nack|比恩=bean the dynamite|巴克=bark the polar bear|哈妮=honey the cat|索尼克exe=?sonic.exe|主X=?lord x|弗利特威=fleetway super sonic",
        ),
        work(
            "马力欧", "super mario,mario kart,mario bros",
            "马力欧=super mario,mario|路易吉=?luigi|碧姬公主=princess peach|酷霸王=bowser|奇诺比奥=?toad|瓦力欧=wario|耀西=?yoshi|黛西=?daisy|罗莎塔=?rosalina|小库巴=?bowser jr|瓦路易吉=?waluigi|咚奇刚=?donkey kong|迪迪刚=diddy kong|卡美克=kamek|奇诺比珂=toadette|凯瑟琳=birdo|" +
                "慢慢龟=koopa troopa|栗宝宝=goomba|嘿呵=?shy guy|球盖姆=lakitu|汪汪=chain chomp|波琳=?pauline",
        ),
        work("塞尔达传说", "legend of zelda,zelda", "塞尔达=princess zelda,zelda"),
        work("最终幻想", "final fantasy,ff7", "蒂法=tifa lockhart,tifa|爱丽丝=aerith gainsborough,aerith|克劳德=cloud strife|萨菲罗斯=sephiroth|雷霆=?lightning|尤菲=yuffie|尤娜=?yuna"),
        work("街头霸王", "street fighter", "春丽=chun li,chunli|隆=?ryu|嘉米=cammy white,?cammy|肯=ken masters,?ken|古烈=?guile|豪鬼=?akuma|布兰卡=blanka"),
        work("生化危机", "resident evil", "艾达·王=ada wong|里昂=leon s kennedy,leon kennedy|克莱尔=claire redfield|吉尔=jill valentine|威斯克=albert wesker,wesker"),
        work("漫威", "marvel", "蜘蛛侠=spider man,spiderman|钢铁侠=iron man,ironman|死侍=deadpool|灭霸=thanos|毒液=?venom"),
        work("DC", "dc comics", "蝙蝠侠=batman|超人=superman|哈莉·奎茵=harley quinn|小丑=?joker|阿尔弗雷德=?alfred"),
        work("星球大战", "star wars", "达斯·维德=darth vader|尤达大师=master yoda,yoda|欧比旺=obi wan kenobi,obi wan"),
        work("哈利·波特", "harry potter", "哈利·波特=harry potter|赫敏=hermione granger,hermione|伏地魔=voldemort|邓布利多=dumbledore|斯内普=severus snape,?snape"),
        work("迪士尼", "disney", "米老鼠=mickey mouse|米妮=minnie mouse|唐老鸭=donald duck|高飞=?goofy|史迪奇=?stitch|艾莎=?elsa|雪宝=?olaf"),
        work("小马宝莉", "my little pony,mlp", "暮光闪闪=twilight sparkle|云宝黛西=rainbow dash|碧琪=pinkie pie|小蝶=fluttershy|苹果杰克=applejack|珍奇=?rarity|宇宙公主=princess celestia"),
        work("瑞克和莫蒂", "rick and morty", "瑞克=rick sanchez|莫蒂=morty smith,?morty"),
        work(
            "玩具熊", "five nights at freddys,fnaf",
            "弗雷迪=freddy fazbear|弹簧陷阱=springtrap|弗莱迪的伙伴邦尼=?bonnie|奇卡=?chica|霍斯=?foxy|威廉·阿夫顿=?william afton|马戏团贝比=?circus baby|芭蕾拉=?ballora|欢乐弗雷迪=?funtime freddy|欢乐霍斯=?funtime foxy|恩纳德=?ennard|熔融弗雷迪=?molten freddy|左撇子=?lefty|" +
                "傀儡=?the puppet,?puppet,?marionette|黄金弗雷迪=?golden freddy|玩具弗雷迪=?toy freddy|玩具邦尼=?toy bonnie|玩具奇卡=?toy chica|曼果=?mangle|气球男孩=?balloon boy|摇滚弗雷迪=?rockstar freddy|摇滚邦尼=?rockstar bonnie|摇滚奇卡=?rockstar chica|" +
                "摇滚霍斯=?rockstar foxy|格拉姆洛克弗雷迪=?glamrock freddy|格拉姆洛克奇卡=?glamrock chica|罗克西=roxanne wolf|蒙哥马利鳄鱼=montgomery gator,?monty|太阳=?sun|月亮=?moon|日食=?eclipse|瓦妮=?vanny|瓦妮莎=?vanessa|格雷戈里=?gregory|卡西=?cassie|" +
                "老男人后果=old man consequences|弹簧皮特邦尼=spring pit bonnie|欢乐奇卡=?funtime chica",
        ),
        work("数码宝贝", "digimon", "亚古兽=agumon|迪路兽=gatomon"),
        work("女神异闻录", "persona 5,persona 4,persona 3", "雨宫莲=amamiya ren|高卷杏=takamaki ann|佐仓双叶=sakura futaba|新岛真=niijima makoto|摩尔加纳=?morgana|鸣上悠=narukami yu|明智吾郎=?akechi"),
        work("我的世界", "minecraft", "史蒂夫=?steve|艾莉克斯=?alex|苦力怕=?creeper|末影人=?enderman|村民=?villager|僵尸=?zombie|骷髅=?skeleton|猪灵=?piglin|监守者=?warden|末影龙=ender dragon|Herobrine=?herobrine"),
        work(
            "边狱巴士", "limbus company,limbus,边狱巴士,边狱公司",
            "李箱=?yi sang|浮士德=?faust|?堂吉诃德=?donquixote,?don quixote|良秀=ryoshu|默尔索=?meursault|鸿璐=?hong lu|希斯克利夫=?heathcliff|以实玛利=?ishmael|罗佳=?rodion|辛克莱=?sinclair|奥提斯=?outis|" +
                "格里高尔=?gregor|但丁=?dante|维吉尔=?vergil|卡门=?carmen|桑丘=?sancho|尤莉=?yuri|克罗默=?kromer|贾惜春=?jia xichun",
        ),
        work(
            "重返未来：1999", "reverse 1999,重返未来1999,重返未来",
            "维尔汀=vertin|十四行诗=?sonetto|星锑=?regulus|槲寄生=druvis iii,druvis|苏芙比=?sotheby|施耐德=?schneider|勿忘我=?forget me not|阿尔卡纳=?arcana|红弩箭=?lilya|百夫长=?centurion|远旅=?voyager|牙仙=?tooth fairy|" +
                "洁西卡=?jessica|曲娘=jiu niangzi|露西=?lucy|卡卡尼亚=kakania|塞梅尔维斯=?semmelweis|马库斯=?marcus",
        ),
        work("少女前线", "girls frontline,少女前线", "春田=?springfield|李-恩菲尔德=?lee enfield|莫辛-纳甘=?mosin nagant|汤姆森=?thompson"),
        work(
            "无职转生", "mushoku tensei,无职转生",
            "鲁迪乌斯=rudeus greyrat,rudeus|洛琪希=roxy migurdia,?roxy|希露菲叶特=sylphiette,?sylphie|艾莉丝=eris boreas greyrat,eris greyrat,?eris|保罗=paul greyrat|塞妮丝=zenith greyrat|莉莉娅=?lilia|" +
                "爱夏=aisha greyrat|诺伦=norn greyrat|基列奴=ghislaine dedoldia,?ghislaine|瑞杰路德=ruijerd superdia,ruijerd|奥尔斯帝德=?orsted|佩尔基乌斯=perugius|人神=?hitogami",
        ),
        work(
            "死神 BLEACH", "bleach,死神",
            "黑崎一护=kurosaki ichigo,?ichigo|朽木露琪亚=kuchiki rukia,?rukia|井上织姬=inoue orihime,?orihime|石田雨龙=ishida uryu|茶渡泰虎=sado yasutora|浦原喜助=urahara kisuke|四枫院夜一=shihouin yoruichi,yoruichi|" +
                "蓝染惣右介=aizen sousuke,?aizen|市丸银=ichimaru gin|更木剑八=zaraki kenpachi|日番谷冬狮郎=hitsugaya toshiro|松本乱菊=matsumoto rangiku|雏森桃=hinamori momo|朽木白哉=kuchiki byakuya",
        ),
        work(
            "致命公司", "lethal company,致命公司",
            "坚果钳=?nutcracker|蕨类怪=?bracken,?flower man|囤积虫=hoarding bug,loot bug|无眼狗=eyeless dog,mouthdog|森林守护者=?forest keeper|面具人=?masked|线圈头=coil-head|重击者=?thumper|狒狒鹰=baboon hawk",
        ),
        work("Deltarune", "deltarune", "拉尔塞=ralsei|苏西=?susie|克里斯=?kris|兰瑟=?lancer|天娜=?tenna|斯帕姆顿=spamton|女王=?queen|伯德利=berdly|杰维尔=jevil|维罗维罗昆=virovirokun"),
        work("波比的游戏时间", "poppy playtime,波比的游戏时间", "长腿妈咪=mommy long legs|哈吉瓦吉=huggy wuggy|亲亲小姐=kissy missy|猫猫=?catnap|狗狗日=dogday|波比=?poppy|原型=?the prototype"),
        work(
            "我的英雄学院", "my hero academia,boku no hero,mha,我的英雄学院",
            "绿谷出久=izuku midoriya,deku|爆豪胜己=katsuki bakugo|轰焦冻=shoto todoroki|欧尔麦特=all might|丽日御茶子=ochaco uraraka|饭田天哉=tenya iida|相泽消太=shota aizawa,?eraser head|心操人使=hitoshi shinso|渡我被身子=himiko toga|死柄木吊=tomura shigaraki|荼毘=?dabi|" +
                "鹰=?hawks|安德瓦=?endeavor|蛙吹梅雨=tsuyu asui|八百万百=momo yaoyorozu|耳郎响香=kyoka jiro",
        ),
        work("阿甘妙世界", "amazing world of gumball,gumball", "佩妮·菲茨杰拉德=penny fitzgerald"),
        work("莉可丽丝", "lycoris recoil", "千束=?chisato"),
        work("精灵高中", "monster high", "德古拉萝拉=draculaura"),
        work("JOJO的奇妙冒险", "jojos bizarre adventure,jojo bizarre adventure,jjba", "迪奥·布兰度=dio brando|虹村亿泰=okuyasu nijimura,okuyasu|安纳苏=anasui"),
        work("战神", "god of war", "奎托斯=kratos"),
        work("行尸走肉", "walking dead,twd", "尼根=negan"),
        work("日常秀", "regular show", "瑞比=?rigby"),
        work("魔法少女小圆", "madoka magica,puella magi", "鹿目圆=madokav,?madoka"),
        work("弹丸论破", "danganronpa", "狛枝凪斗=nagito"),
        work("小魔女学园", "little witch academia", "篝敦子=akko kagari"),
        work("Hellsing", "hellsing", "阿鲁卡多=?alucard"),
        work("半衰期", "half life", "爱丽克斯·凡斯=alyx vance"),
        work("HFJ ONE", "hfjone,hfj one", "艾里=?airy"),
        work("铁拳", "tekken", "阿丽莎=?alisa"),
        work("猫头鹰魔法社", "owl house", "阿米蒂=?amity"),
        work("武士杰克", "samurai jack", "阿库=?aku"),
        work("嘿！阿诺德", "hey arnold", "阿诺德=?arnold"),
        work("地狱客栈", "hazbin hotel", "阿拉斯托=?alastor"),
        work("地平线", "horizon zero dawn,horizon forbidden west", "埃洛伊=aloy"),
        work("头文字D", "initial d", "凉介=?ryosuke"),
        // 真人（T-194 的表里带来的）：英文名旁边写上中文名，标明是真人；不帮着搜，见 [Work.asks]。
        // 认得出是 K-pop，和角色同名的（kazuha）才不会被当成角色。
        work(
            "K-pop", "kpop,k pop,le sserafim,blackpink,aespa,itzy,babymonster,2ne1,bts",
            "李知恩=?iu|田柾国=jungkook|朴智旻=?jimin|闵玧其=?suga|金智秀=?jisoo|朴彩英=?rose,?rosé|金珍妮=?jennie|申留真=?ryujin|黄礼志=?yeji|李彩领=chaeryeong|崔智秀=?lia|金多贤=dahyun|凑崎纱夏=?sana|名井南=?mina|平井桃=?momo|林娜琏=nayeon|俞定延=jeongyeon|朴志效=jihyo|" +
                "边伯贤=baekhyun|朴灿烈=chanyeol|吴世勋=?sehun|朴春=2ne1parkbom,park bom|柳智敏=aespa karina,?karina|金雪炫=aoa seolhyun,seolhyun|郑雅譞=?ahyeon",
            asks = false,
        ),
        work(
            "真人声音", "celebrity,celebrities,rappers",
            "迈克尔·杰克逊=michael jackson|埃米纳姆=eminem|爱莉安娜·格兰德=ariana grande|碧昂丝=beyonce|泰勒·斯威夫特=taylor swift|蕾哈娜=rihanna|坏兔子=bad bunny|杜基=duki|阿努埃尔=anuel aa|奥苏纳=ozuna|劳尔·亚历杭德罗=rauw alejandro|埃拉迪奥·卡里翁=eladio carrion|" +
                "古斯塔沃·塞拉蒂=gustavo cerati|乔吉=?joji|尔科米=rkomi|齐亚克=ziak|查利=?charly|库科=?cuco|凯蒂·B=katy b|21·萨维奇=21savage|图帕克=2pac|50美分=50cent|6LACK=6lack|阿莉雅=?aaliyah|阿黛尔=?adele|阿多=?ado|艾梅尔=?aimer|艾塔娜=?aitana|阿肯=akon|艾莉婕=alizee|" +
                "阿尔瓦罗·迪亚斯=alvaro diaz|安德烈斯·卡拉马罗=andres calamaro|阿曼达=?amanda|安德烈=?andre|阿加莎=?agatha|阿德里安·巴尔巴=adrian barba|阿古斯丁=?agustin|阿曼多=?amadou|阿贝尔·平托斯=abel pintos|阿布埃莱特=abuelete|阿布埃洛=?abuelo|阿德里安=?adrian|斯普林=spreen|" +
                "埃尔·马里亚纳=el mariana|布莱恩特·迈尔斯=bryant myers|海莉·威廉姆斯=hayley williams|柠檬恶魔=lemon demon|莫拉=?mora|海克·三和弦=jaique tres acordes|富加梅梅斯=fugamemes|贡帕=?gongpa|玛丽博客=maryblog|萨博里多=saborido|佩克诺=pekeno|科里·芒奇=cori munch|" +
                "乌利斯科弗斯=uliscovers|杰伊=?jay|莉莉=?lily|雨宫天=amamiya sora",
            asks = false,
        ),
        // 表里只写了「动漫/游戏」、查不出是哪一部的：名字旁边写着这几个字才认，搜的时候不换写法。
        work("动漫/游戏", "动漫/游戏", "阿基拉=?akira|阿基=?aki|阿鲁=?al|阿米=?ami", asks = false),
        // 只写了 honkai 的，看不出是哪一部。
        work("崩坏", "honkai"),
    )

    /** 说的是一大类，不是哪一部：写着它，不妨碍认出别的作品里的角色。 */
    private val BROAD = setOf("崩坏", "虚拟主播", "真人声音", "动漫/游戏")

    /** 里面都是真人的那两部，和说的是一大类、不是哪个人的写法。 */
    private val REAL = setOf("K-pop", "真人声音")
    private val GENRES = setOf("kpop", "celebrity", "celebrities", "rappers")

    /** 不是哪部作品里的谁、仓库写明不是真人声音的那些，在离线精标里归在这一组。 */
    const val ORIGINAL = "原创声线"

    /** 这些名字是在形容声音：打「温柔少女」照旧拆成声线和风格，不当成角色，所以不进 [people]。 */
    private const val ORIGINALS =
        "温柔少女 帅气少女 清爽少女 沉静少女 清脆少女 甜美少女 活力少女 慵懒少女 清冷少女 率性少女 纯真少女 元气少女 飒爽少女 婉约少女 冷艳少女 治愈少女 灵动少女 " +
            "温柔女声 清亮女声 沉稳男声 青年男声"

    /** [label] 是不是一部认得的作品的名字（卡片标签上写的那个）。 */
    fun isWork(label: String): Boolean = label in labels

    private val labels: Set<String> = WORKS.mapTo(HashSet()) { it.label }

    /**
     * 拿这部作品去搜时打什么字：词表认得的写中文，不认得的写英文名，不然英文站上一个也搜不到。
     * 真人、说不清是哪一部的（[Work.asks] 为 false）不给。
     */
    fun asWords(label: String): String? {
        val work = WORKS.firstOrNull { it.label == label && it.asks } ?: return null
        return label.takeIf(CommunityWords::isTitle) ?: work.names.first()
    }

    /** 只留字母、数字和汉字，小写。`Ch'en`、`D.Va` 这种照样认。 */
    private fun key(text: String): String = text.lowercase(Locale.ROOT).filter(Char::isLetterOrDigit)

    private val works: Map<String, String> = buildMap { for (work in WORKS) for (name in work.names) put(key(name), work.label) }

    private val cast: Map<String, List<Entry>> = buildList {
        for (work in WORKS) for (line in work.cast.split('|').filter(String::isNotEmpty)) {
            val known = Known(line.substringBefore('=').removePrefix("?"), work.label)
            val spellings = line.substringAfter('=').split(',')
            val sure = !line.startsWith('?') && known.chinese.length >= SURE && spellings.any { !it.startsWith("?") }
            add(Entry(known, key(known.chinese), full = sure, risky = !sure))
            for (written in spellings) {
                val risky = written.startsWith('?')
                val words = written.removePrefix("?").split(' ')
                add(Entry(known, key(words.joinToString("")), full = words.size > 1 && !risky, risky = risky))
                if (words.size == 2) add(Entry(known, key(words[1] + words[0]), full = !risky, risky = risky))
            }
        }
    }.groupBy { it.key }

    /**
     * 单独出现时谁都能叫的写法（比对用的字）。只要有一处标了 `?`，同样的字在哪部作品里都算：
     * `don quixote` 和 `donquixote`、两部作品里的 `skadi`，比对的时候是同一串，不能一处说准、一处说不准。
     */
    val doubtful: Set<String> = cast.filterValues { entries -> entries.any { it.risky } }.keys

    /**
     * 打中文名去搜时，换成哪几种英文写法：`胡桃` → `hutao`、`hu tao`。只有一个字的不收：「空」「刃」谁都会打。
     * 对方搜的是单词的开头，连着写和分开写是两回事；名字单写就够准的，不用连姓一起搜。
     */
    val asked: Map<String, List<String>> = buildMap<String, LinkedHashSet<String>> {
        for (work in WORKS) if (work.asks) for (line in work.cast.split('|').filter(String::isNotEmpty)) {
            val chinese = line.substringBefore('=').removePrefix("?").substringBefore('（').lowercase(Locale.ROOT)
            if (chinese.length < 2 || chinese.none { it in '\u4e00'..'\u9fff' }) continue
            val written = writings(line.substringAfter('=').split(',').map { it.removePrefix("?") })
            for (name in setOf(chinese, chinese.replace("·", ""))) getOrPut(name) { LinkedHashSet() } += written
        }
    }.mapValues { (_, written) -> written.take(MAX_WRITINGS) }

    private fun writings(spellings: List<String>): List<String> {
        val (apart, single) = spellings.partition { ' ' in it }
        val short = single.filter { it.length >= CLEAR }.minByOrNull { it.length }
        val spaced = apart.minByOrNull { it.length }
        return when {
            short == null -> spaced?.let { listOf(it, it.replace(" ", "")) } ?: single
            spaced != null && key(spaced) == key(short) -> listOf(short, spaced)
            else -> listOf(short)
        }
    }

    /** 帮着搜的一个虚构角色。[written] 是英文站上的写法，最多两种；[spellings] 是认得的全部英文写法。 */
    class Person(val name: String, val work: String, val written: List<String>, val spellings: List<String>)

    /** 帮着搜的作品，和认得的写法。 */
    class Title(val label: String, val names: List<String>)

    /**
     * 准许反查的只有这些：虚构角色、虚拟主播和作品。真人、说不清是谁的（[Work.asks] 为 false）在这一步就进不来，
     * 后面的拼音、首字母、错字、联想和离线索引都从这里建，不另开口子。只有一个字的不收：「空」「刃」谁都会打。
     */
    val people: List<Person> = everyone().filter { it.name.length >= 2 } + original("猫白灵", "maobailing")

    /** 准许摆出来的，按作品和名字找。比 [people] 多了只有一个字的：不能拿「空」去反查，搜「原神」时照样列得出他。真人一样进不来。 */
    val fiction: Map<Pair<String, String>, Person> = (everyone() + original("猫白灵", "maobailing") + ORIGINALS.split(' ').map { original(it) }).associateBy { it.work to it.name }

    private fun original(name: String, vararg spellings: String) = Person(name, ORIGINAL, spellings.toList(), spellings.toList())

    private fun everyone(): List<Person> = buildList {
        for (work in WORKS) if (work.asks) for (line in work.cast.split('|').filter(String::isNotEmpty)) {
            val name = line.substringBefore('=').removePrefix("?").substringBefore('（')
            val spellings = line.substringAfter('=').split(',').map { it.removePrefix("?") }
            add(Person(name, work.label, writings(spellings).take(MAX_WRITINGS), spellings))
        }
    }.distinctBy { it.work to it.name }

    val titles: List<Title> = WORKS.filter { it.asks }.map { Title(it.label, it.names) } + Title(ORIGINAL, listOf("original voice", ORIGINAL, "原创"))

    private val real = WORKS.filter { it.label in REAL }

    /** 真人的中文名，长的在前。只用来答一句「这是真人」，不带是谁，也查不回任何音色。 */
    private val realChinese: Map<Char, List<String>> = real.flatMap { it.cast.split('|') }.map { it.substringBefore('=').removePrefix("?") }
        .flatMap { listOf(it, it.replace("·", "")) }.map { it.lowercase(Locale.ROOT) }.filter { name -> name.length >= 2 && name.any { it in '\u4e00'..'\u9fff' } }
        .distinct().sortedByDescending { it.length }.groupBy { it.first() }

    private val realLatin: Map<String, Boolean> = buildMap {
        for (work in real) {
            for (name in work.names) if (key(name) !in GENRES) put(key(name), true)
            // `rosé` 去掉音标就是 `rose`：谁都能叫的那种说了算。
            for (written in work.cast.split('|').flatMap { it.substringAfter('=').split(',') }) key(SearchWords.flat(written)).let { put(it, !written.startsWith('?') && get(it) != false) }
        }
    }

    override fun realAt(text: String, at: Int): Int = realChinese[text[at]].orEmpty().firstOrNull { text.startsWith(it, at) }?.length ?: 0

    /** `jay`、`rose` 这种谁都能叫的，要整句只有它才算。 */
    override fun isReal(latin: String, alone: Boolean): Boolean = realLatin[latin]?.let { sure -> sure || alone } ?: false

    /** 一共收了多少个角色。 */
    val size: Int get() = WORKS.sumOf { work -> work.cast.split('|').count(String::isNotEmpty) }

    private val HUMP = Regex("(?<=[a-z])(?=[A-Z])|(?<=[A-Z])(?=[A-Z][a-z])")
    private val OUTSIDE = Regex("[^\\p{L}\\p{N}'+.]+")
    private const val SURE = 4

    /** 英文名不到这么长的（ame、ina），单拿去搜什么都沾边。 */
    private const val CLEAR = 4
    private const val MAX_WRITINGS = 2
    private const val WIDEST = 5
    private const val MAX_WORDS = 24

    /** 拆成一个个单词；连着写的按大小写断开，`RaidenShogun` 是两个。 */
    private fun words(text: String): List<String> = text.replace(HUMP, " ").split(OUTSIDE).map(::key).filter { it.isNotEmpty() }.take(MAX_WORDS)

    /** 从第 [from] 个单词起，连着几个拼起来，长的在前。 */
    private fun runs(words: List<String>, from: Int): Sequence<Pair<String, Int>> =
        (minOf(WIDEST, words.size - from) downTo 1).asSequence().map { words.subList(from, from + it).joinToString("") to it }

    /** 这段字里提到了哪些作品。 */
    fun works(text: String): Set<String> {
        val words = words(text)
        val found = LinkedHashSet<String>()
        var at = 0
        while (at < words.size) {
            val hit = runs(words, at).firstOrNull { it.first in works }
            if (hit != null) found += works.getValue(hit.first)
            at += hit?.second ?: 1
        }
        // 汉字之间没有空格，直接找。
        if (text.any { it in '\u4e00'..'\u9fff' }) for ((name, label) in works) if (name.first() in '\u4e00'..'\u9fff' && name in text) found += label
        return found
    }

    /** 去掉提到的作品名；去完什么都不剩（角色和作品同名）就原样还回来。 */
    fun withoutWorks(parts: List<String>): List<String> = besides(parts).ifEmpty { parts }

    /** 除了作品名什么都没说。 */
    fun onlyWorks(parts: List<String>): Boolean = besides(parts).isEmpty()

    private fun besides(parts: List<String>): List<String> {
        val left = ArrayList<String>()
        var at = 0
        while (at < parts.size) {
            val hit = (minOf(WIDEST, parts.size - at) downTo 1).firstOrNull { key(parts.subList(at, at + it).joinToString("")) in works }
            if (hit == null) left += parts[at]
            at += hit ?: 1
        }
        return left
    }

    private val chineseWorks = (works.keys + WORKS.map { it.label }).filter { name -> name.any { it in '\u4e00'..'\u9fff' } }.distinct().sortedByDescending { it.length }

    /** 汉字连着写的（「绝区零女角色」），把里面的作品名抠掉。 */
    fun cutWorks(text: String): String = chineseWorks.fold(text) { left, name -> left.replace(name, "") }

    /** 认人的时候看得到的出处。[firm] 为 false：只知道仓库里提过好几部，没说这个文件是哪一部的。 */
    class Scope(val works: Set<String>, val firm: Boolean = true)

    /**
     * [near] 是文件名和它外面的文件夹上写着的作品，[around] 是仓库的名字和标签里提到的。近处写着的说了算：
     * 标签里有星穹铁道的大杂烩仓库，`DC Comics/Robin.zip` 也还是 DC 的罗宾。近处没写，才看仓库。
     */
    fun scope(near: Set<String>, around: Set<String>): Scope = when {
        near.isEmpty() -> Scope(around, firm = around.count { work -> work !in BROAD || around.none { it != work && work in it } } <= 1)
        // 只写了「崩坏」「虚拟主播」的，具体是里面哪一部，再看仓库有没有说。
        near.all { it in BROAD } -> Scope(near + around.filter { work -> near.any { it in work } })
        else -> Scope(near)
    }

    /**
     * 这个名字是谁。[name] 是去掉了训练参数的名字。认不准返回 null。
     * 出处对不上的不认：写着「原神」的仓库里的 robin 不会是星铁的知更鸟。容易撞名的，还得说得准出处是哪一部。
     */
    fun find(name: String, seen: Scope): Known? {
        val words = words(name)
        if (words.isEmpty()) return null
        val whole = words.joinToString("")
        pick(cast[whole].orEmpty(), seen, whole = true)?.let { return it }
        for (width in minOf(WIDEST, words.size) downTo 1) {
            val people = (0..words.size - width).mapNotNull { at -> pick(cast[words.subList(at, at + width).joinToString("")].orEmpty(), seen, whole = false) }.distinct()
            if (people.isNotEmpty()) return people.singleOrNull()
        }
        return null
    }

    private fun pick(entries: List<Entry>, seen: Scope, whole: Boolean): Known? {
        // 只写了「崩坏」「虚拟主播」这种大类的，里面哪一部的角色都算对得上。
        fun here(entry: Entry) = seen.works.any { it == entry.known.work || (it in BROAD && it in entry.known.work) }
        // 和作品同名的（索尼克、马力欧），名字里还有别的字时说的多半是作品：MarioKart64 不是马力欧的声音。
        val possible = if (whole) entries else entries.filter { it.full || it.key !in works }
        val sure = possible.filter { here(it) && (seen.firm || it.key !in doubtful) }
            .ifEmpty { possible.filter { it.key !in doubtful && (it.full || (whole && (seen.works - BROAD).isEmpty())) } }
        return sure.map { it.known }.distinct().singleOrNull()
    }
}
