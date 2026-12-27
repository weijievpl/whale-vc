/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import java.util.Locale

/**
 * 常见角色的中文名和出处（纯 JVM，全在本地，不联网）。只管怎么显示：不推荐谁，不带任何仓库和作者，也不改文件名和装好以后的名字。
 *
 * 收的都是虚构角色和虚拟主播，不收真人。宁可认不出，不能认错：
 * 单独一个英文名要整个名字对得上才算；容易和别人撞名的（写作 `?amber`）还要在文件夹名或仓库名里看到它的出处。
 * 连名带姓的（写作 `raiden shogun`）前后有别的字也认，名和姓倒过来写也认。
 * 本来就写着中文的，四个字以上直接认；「女士」「爱丽丝」这种谁都能叫，也要看到出处。
 */
internal object CharacterNames {
    /** 认出来的一个角色：中文名、出自哪里。 */
    data class Known(val chinese: String, val work: String)

    private class Entry(val known: Known, val key: String, val full: Boolean, val risky: Boolean)

    /** 一部作品：显示的出处、在名字里会怎么写、里面的角色。 */
    private class Work(val label: String, val names: List<String>, val cast: String)

    private fun work(label: String, names: String, cast: String = "") = Work(label, names.split(','), cast)

    private val WORKS = listOf(
        work(
            "原神", "genshin impact,genshin,原神",
            "胡桃=hu tao,hutao|甘雨=ganyu|神里绫华=ayaka,kamisato ayaka|神里绫人=ayato,kamisato ayato|迪卢克=diluc|优菈=eula|菲谢尔=fischl|芙宁娜=furina|芙卡洛斯=focalors|" +
                "雷电将军=raiden,raiden shogun,raiden ei|纳西妲=nahida|可莉=klee|刻晴=keqing|申鹤=shenhe|夜兰=yelan|八重神子=yae miko|钟离=zhongli|温迪=venti|魈=?xiao|" +
                "达达利亚=childe,tartaglia|枫原万叶=kaedehara kazuha,?kazuha|宵宫=yoimiya|珊瑚宫心海=sangonomiya kokomi,?kokomi|荒泷一斗=arataki itto,?itto|五郎=?gorou|" +
                "九条裟罗=kujou sara,?sara|久岐忍=kuki shinobu,?shinobu,?kuki|早柚=?sayu|托马=?thoma|鹿野院平藏=shikanoin heizou,heizou|妮露=nilou|赛诺=cyno|提纳里=tighnari|" +
                "艾尔海森=alhaitham,?alhaitam|大慈树王=greater lord rukkhadevata,?rukkhadevata|卡维=kaveh|迪希雅=dehya|莱依拉=?layla|坎蒂丝=?candace|珐露珊=faruzan|柯莱=collei|多莉=?dori|散兵=scaramouche|流浪者=?wanderer|七七=?qiqi|" +
                "迪奥娜=?diona|香菱=xiangling|行秋=xingqiu|重云=chongyun|北斗=beidou|凝光=ningguang|烟绯=yanfei|云堇=?yun jin,?yunjin|瑶瑶=?yaoyao|白术=baizhu|莫娜=?mona|琴=?jean|" +
                "丽莎=?lisa|芭芭拉=?barbara|安柏=?amber|凯亚=?kaeya|诺艾尔=?noelle|班尼特=?bennett|雷泽=?razor|砂糖=?sucrose|阿贝多=?albedo|罗莎莉亚=?rosaria|辛焱=xinyan|荧=?lumine|" +
                "空=?aether|派蒙=paimon|林尼=?lyney|琳妮特=?lynette|菲米尼=freminet|那维莱特=neuvillette|莱欧斯利=wriothesley|娜维娅=?navia|克洛琳德=clorinde|阿蕾奇诺=arlecchino|" +
                "夏洛蒂=?charlotte|千织=chiori|夏沃蕾=chevreuse|希格雯=sigewinne|艾梅莉埃=?emilie|闲云=xianyun|嘉明=?gaming|玛拉妮=mualani|基尼奇=kinich|卡齐娜=?kachina|希诺宁=xilonen|" +
                "玛薇卡=mavuika|茜特菈莉=citlali|恰斯卡=?chasca|欧洛伦=ororon|伊安珊=iansan|瓦雷莎=?varesa|爱可菲=?escoffier|丝柯克=skirk|哥伦比娅=?columbina|戴因斯雷布=dainsleif|" +
                "女士=la signora,?signora|绮良良=?kirara|米卡=?mika",
        ),
        work(
            "崩坏：星穹铁道", "honkai star rail,star rail,hsr,星穹铁道,崩铁,星铁",
            "三月七=march 7th,march7th,?march 7|丹恒=dan heng,danheng|姬子=?himeko|瓦尔特=?welt|卡芙卡=?kafka|刃=?blade|银狼=silver wolf|布洛妮娅=?bronya|希儿=?seele|杰帕德=gepard|" +
                "希露瓦=?serval|娜塔莎=?natasha|佩拉=?pela|克拉拉=?clara|史瓦罗=svarog|桑博=?sampo|虎克=?hook|卢卡=?luka|玲可=?lynx|托帕=?topaz|景元=jing yuan,jingyuan|彦卿=yanqing|" +
                "符玄=fu xuan,fuxuan|青雀=qingque|素裳=sushang|停云=tingyun|白露=?bailu|罗刹=?luocha|驭空=yukong|镜流=jingliu|桂乃芬=guinaifen|藿藿=?huohuo|寒鸦=?hanya|雪衣=?xueyi|" +
                "黑天鹅=?black swan|花火=?sparkle|黄泉=?acheron|砂金=aventurine|阮·梅=ruan mei,ruanmei|真理医生=dr ratio,?ratio|银枝=?argenti|米沙=?misha|加拉赫=?gallagher|知更鸟=?robin|" +
                "星期日=?sunday|波提欧=boothill|流萤=?firefly|翡翠=?jade|云璃=yunli|椒丘=jiaoqiu|飞霄=feixiao|灵砂=lingsha|乱破=?rappa|黑塔=the herta,?herta|艾丝妲=?asta|阿兰=?arlan|" +
                "帕姆=pom pom|阿格莱雅=aglaea|缇宝=?tribbie|万敌=?mydei|遐蝶=castorice|那刻夏=?anaxa|风堇=?hyacine|赛飞儿=?cipher|白厄=phainon|昔涟=?cyrene|忘归人=?fugue|真珠=?pearl|刻律德菈=cerydra|大丽花=?the dahlia,?dahlia|海瑟音=hysilens|长夜月=?evernight|爻光=?yao guang",
        ),
        work(
            "崩坏3", "honkai impact 3rd,honkai impact,hi3,崩坏3,崩坏三",
            "琪亚娜=kiana kaslana,?kiana|雷电芽衣=raiden mei|布洛妮娅=bronya zaychik,?bronya|德丽莎=theresa apocalypse,?theresa|符华=fu hua,fuhua|爱莉希雅=elysia|丽塔=?rita|幽兰黛尔=durandal|" +
                "希儿=seele vollerei,?seele|姬子=murata himeko,?himeko",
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
                "派派=?piper|11号=soldier 11|月城柳=tsukishiro yanagi,?yanagi|浅羽悠真=asaba harumasa,harumasa|莱特=?lighter|耀嘉音=astra yao|伊芙琳=?evelyn|薇薇安=?vivian|铃=?belle|哲=?wise|仪玄=yixuan",
        ),
        work(
            "蔚蓝档案", "blue archive,蔚蓝档案,碧蓝档案",
            "砂狼白子=sunaookami shiroko,?shiroko|小鸟游星野=takanashi hoshino,?hoshino|黑见芹香=kuromi serika,?serika|奥空绫音=okusora ayane,?ayane|阿罗娜=arona|普拉娜=?plana|" +
                "天童爱丽丝=tendou aris,tendou arisu,tendou alice,?aris,?arisu,?alice|才羽桃井=saiba momoi,?momoi|才羽绿=saiba midori,?midori|花冈柚子=hanaoka yuzu,?yuzu|早濑优香=hayase yuuka,?yuuka|" +
                "生盐诺亚=ushio noa,?noa|空崎日奈=sorasaki hina,?hina|天雨亚子=amau ako,?ako|银镜伊织=shiromi iori,?iori|火宫千夏=hinomiya chinatsu,?chinatsu|陆八魔阿露=rikuhachima aru,?aru|" +
                "浅黄睦月=asagi mutsuki,?mutsuki|鬼方佳代子=onikata kayoko,?kayoko|伊草遥=igusa haruka,?haruka|圣园未花=misono mika,?mika|桐藤渚=kirifuji nagisa,?nagisa|百合园圣娅=yurizono seia,?seia|" +
                "阿慈谷日富美=ajitani hifumi,?hifumi|下江小春=shimoe koharu,?koharu|白洲梓=shirasu azusa,?azusa|浦和花子=urawa hanako,?hanako|飞鸟马时=asuma toki,?toki|" +
                "一之濑明日奈=ichinose asuna,?asuna|角楯花凛=kakudate karin,?karin|美甘尼禄=mikamo neru,?neru|室笠朱音=murokasa akane,?akane|狐坂若藻=kosaka wakamo,wakamo|久田泉奈=kuda izuna,?izuna|" +
                "春原瞬=sunohara shun,?shun|龙华妃咲=ryuuge kisaki,?kisaki|锭前纱织=joumae saori,?saori|秤亚津子=hakari atsuko,?atsuko|戒野美咲=imashino misaki,?misaki|槌永日和=tsuchinaga hiyori,?hiyori",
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
                "鹰岭琉依=takane lui,?lui|博衣小夜璃=hakui koyori,?koyori|沙花叉克萝耶=sakamata chloe,?chloe|风真伊吕波=kazama iroha,?iroha",
        ),
        work("虚拟主播", "vtuber", "绊爱=kizuna ai,kizunaai"),
        work(
            "虚拟歌手", "vocaloid",
            "初音未来=hatsune miku,miku|镜音铃=kagamine rin|镜音连=kagamine len|巡音流歌=megurine luka|洛天依=luo tianyi,luotianyi|言和=?yanhe|重音Teto=kasane teto,teto",
        ),
        work(
            "赛马娘", "uma musume,赛马娘",
            "特别周=special week|无声铃鹿=silence suzuka|东海帝皇=tokai teio|目白麦昆=mejiro mcqueen|黄金船=gold ship,goldship|大和赤骥=daiwa scarlet|伏特加=?vodka|小栗帽=oguri cap|" +
                "玉藻十字=tamamo cross|米浴=rice shower|爱丽速子=agnes tachyon|曼城茶座=manhattan cafe|鲁道夫象征=symboli rudolf|丸善斯基=maruzensky|草上飞=grass wonder|神鹰=el condor pasa|" +
                "春乌拉拉=haru urara|北部玄驹=kitasan black|里见光钻=satono diamond|双涡轮=twin turbo|优秀素质=nice nature|美浦波旁=mihono bourbon|待兼诗歌剧=matikanetannhauser|" +
                "待兼福来=matikanefukukitaru|真机伶=curren chan",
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
        work("葬送的芙莉莲", "sousou no frieren,frieren", "芙莉莲=frieren|菲伦=?fern|修塔尔克=?stark|辛美尔=?himmel"),
        work("孤独摇滚！", "bocchi the rock,bocchi", "后藤一里=gotoh hitori,goto hitori,bocchi|伊地知虹夏=ijichi nijika,?nijika|山田凉=yamada ryo|喜多郁代=kita ikuyo"),
        work("间谍过家家", "spy x family,spyxfamily", "阿尼亚=anya forger,?anya|约尔=yor forger,?yor|劳埃德=loid forger,?loid"),
        work(
            "咒术回战", "jujutsu kaisen,jjk",
            "五条悟=gojo satoru,gojou satoru,?gojo|虎杖悠仁=itadori yuji,itadori yuuji,?itadori|伏黑惠=fushiguro megumi|钉崎野蔷薇=kugisaki nobara,?nobara|宿傩=ryomen sukuna,sukuna|夏油杰=geto suguru|七海建人=nanami kento",
        ),
        work(
            "鬼灭之刃", "demon slayer,kimetsu no yaiba,kimetsu",
            "灶门炭治郎=kamado tanjiro,tanjiro|灶门祢豆子=kamado nezuko,nezuko|我妻善逸=agatsuma zenitsu,zenitsu|嘴平伊之助=hashibira inosuke,inosuke|蝴蝶忍=kocho shinobu,?shinobu|" +
                "炼狱杏寿郎=rengoku kyojuro,rengoku|鬼舞辻无惨=kibutsuji muzan,muzan|富冈义勇=tomioka giyu,?giyu|猗窝座=?akaza",
        ),
        work("进击的巨人", "attack on titan,shingeki no kyojin", "艾伦=eren yeager,eren jaeger,?eren|三笠=mikasa ackerman,?mikasa|利威尔=levi ackerman,?levi|阿尔敏=armin arlert,?armin|埃尔文=erwin smith"),
        work("航海王", "one piece", "路飞=monkey d luffy,luffy|索隆=roronoa zoro,?zoro|娜美=?nami|山治=?sanji|罗宾=nico robin|乌索普=usopp|乔巴=tony tony chopper,?chopper|乌塔=?uta"),
        work(
            "火影忍者", "naruto",
            "漩涡鸣人=uzumaki naruto,naruto|宇智波佐助=uchiha sasuke,sasuke|春野樱=haruno sakura|旗木卡卡西=hatake kakashi,kakashi|宇智波鼬=uchiha itachi,?itachi|日向雏田=hyuga hinata|宇智波斑=uchiha madara,?madara|我爱罗=gaara",
        ),
        work("龙珠", "dragon ball,dragonball,dbz", "孙悟空=son goku,goku|贝吉塔=vegeta|弗利萨=frieza|孙悟饭=son gohan,?gohan|比克=?piccolo|布尔玛=?bulma"),
        work("美少女战士", "sailor moon", "月野兔=tsukino usagi"),
        work("名侦探柯南", "detective conan,case closed", "江户川柯南=edogawa conan,?conan|灰原哀=haibara ai,?haibara|毛利兰=mouri ran|工藤新一=kudo shinichi|怪盗基德=kaito kid|安室透=amuro tooru,amuro toru|赤井秀一=akai shuichi"),
        work("哆啦A梦", "doraemon", "哆啦A梦=doraemon|大雄=nobita nobi,nobita|静香=?shizuka"),
        work("蜡笔小新", "crayon shin chan", "野原新之助=nohara shinnosuke,shin chan,shinchan"),
        work("宝可梦", "pokemon,宝可梦", "皮卡丘=pikachu|小智=ash ketchum"),
        work("海绵宝宝", "spongebob squarepants,spongebob", "海绵宝宝=spongebob squarepants,spongebob|派大星=patrick star|章鱼哥=squidward tentacles,squidward|蟹老板=mr krabs,?krabs|痞老板=?plankton|珊迪=sandy cheeks"),
        work("辉夜大小姐想让我告白", "kaguya sama", "四宫辉夜=shinomiya kaguya|藤原千花=fujiwara chika"),
        work("我推的孩子", "oshi no ko", "星野爱=hoshino ai|星野阿库亚=hoshino aqua,aquamarine hoshino|星野露比=hoshino ruby|有马加奈=arima kana|黑川茜=kurokawa akane"),
        work("魔女之旅", "wandering witch,majo no tabitabi", "伊蕾娜=elaina"),
        work("刀剑神域", "sword art online", "亚丝娜=yuuki asuna,?asuna|桐人=kirito|诗乃=?sinon"),
        work("五等分的新娘", "quintessential quintuplets,gotoubun", "中野一花=nakano ichika|中野二乃=nakano nino|中野三玖=nakano miku|中野四叶=nakano yotsuba|中野五月=nakano itsuki"),
        work("电锯人", "chainsaw man", "玛奇玛=makima|电次=denji|帕瓦=?power|蕾塞=?reze|早川秋=hayakawa aki"),
        work("新世纪福音战士", "neon genesis evangelion,evangelion", "绫波丽=ayanami rei|明日香=asuka langley,?asuka|碇真嗣=ikari shinji|葛城美里=katsuragi misato|渚薰=nagisa kaworu"),
        work("轻音少女", "keion", "平泽唯=hirasawa yui|秋山澪=akiyama mio|田井中律=tainaka ritsu|琴吹紬=kotobuki tsumugi|中野梓=nakano azusa"),
        work(
            "Fate", "fate grand order,fate stay night,fate zero,fgo",
            "阿尔托莉雅=artoria pendragon,altria pendragon,artoria,?saber|远坂凛=tohsaka rin|间桐樱=matou sakura|卫宫士郎=emiya shirou|卫宫切嗣=emiya kiritsugu|吉尔伽美什=gilgamesh|伊莉雅=illyasviel,?illya|" +
                "玛修=mash kyrielight|阿斯托尔福=astolfo|埃列什基伽勒=ereshkigal",
        ),
        work(
            "英雄联盟", "league of legends,英雄联盟",
            "金克丝=?jinx|阿狸=ahri|凯特琳=caitlyn|拉克丝=?lux|提莫=teemo|亚索=yasuo|永恩=?yone|劫=?zed|伊泽瑞尔=ezreal|卡特琳娜=?katarina|厄运小姐=?miss fortune|盖伦=?garen|德莱厄斯=?darius|" +
                "德莱文=draven|锤石=?thresh|萨勒芬妮=?seraphine|阿卡丽=?akali|伊芙琳=?evelynn|卡莎=kai'sa,?kaisa|瑟提=?sett|派克=?pyke|莫德凯撒=mordekaiser",
        ),
        work(
            "守望先锋", "overwatch",
            "猎空=?tracer|黑百合=widowmaker|天使=?mercy|源氏=?genji|半藏=hanzo|死神=?reaper|狂鼠=junkrat|温斯顿=?winston|雾子=?kiriko|黑影=?sombra|法老之鹰=pharah|安娜=?ana",
        ),
        work(
            "无畏契约", "valorant",
            "捷风=?jett|贤者=?sage|雷兹=?raze|芮娜=?reyna|奇乐=killjoy|蝰蛇=?viper|幽影=?omen|不死鸟=?phoenix|猎枭=?sova|零=?cypher|霓虹=?neon|尚勃勒=?chamber|暮蝶=?clove|盖可=?gekko|黑梦=?fade",
        ),
        work(
            "明日方舟", "arknights,明日方舟",
            "阿米娅=amiya|德克萨斯=?texas|能天使=exusiai|斯卡蒂=skadi|凯尔希=kal'tsit|陈=?chen|拉普兰德=lappland|银灰=silverash|史尔特尔=surtr|幽灵鲨=?specter|临光=nearl|煌=?blaze|泥岩=mudrock|" +
                "铃兰=?suzuran|普瑞赛斯=?priestess|可露希尔=?closure|缪尔赛思=muelsyse|令=?ling|夕=?dusk|年=?nian",
        ),
        work("碧蓝航线", "azur lane,碧蓝航线", "贝尔法斯特=?belfast|赤城=?akagi|加贺=?kaga|大凤=taihou|爱宕=atago|企业=?enterprise|拉菲=?laffey|标枪=?javelin|绫波=?ayanami|信浓=?shinano|独角兽=?unicorn"),
        work("胜利女神：NIKKE", "goddess of victory nikke,nikke", "拉毗=?rapi|阿妮斯=?anis|尼恩=?neon|红莲=?scarlet|桃乐丝=?dorothy|白雪公主=?snow white"),
        work(
            "东方Project", "touhou",
            "博丽灵梦=hakurei reimu,reimu|雾雨魔理沙=kirisame marisa,?marisa|琪露诺=cirno|芙兰朵露=flandre scarlet,flandre|蕾米莉亚=remilia scarlet,remilia|十六夜咲夜=izayoi sakuya,?sakuya|" +
                "帕秋莉=patchouli knowledge,?patchouli|魂魄妖梦=konpaku youmu,youmu|西行寺幽幽子=saigyouji yuyuko,yuyuko|八云紫=yakumo yukari|古明地恋=komeiji koishi,koishi|古明地觉=komeiji satori,?satori|" +
                "射命丸文=shameimaru aya|东风谷早苗=kochiya sanae",
        ),
        work("索尼克", "sonic the hedgehog,sonic", "索尼克=sonic the hedgehog,sonic|夏特=shadow the hedgehog,?shadow|塔尔斯=?tails|纳克鲁斯=?knuckles|艾咪=amy rose|蛋头博士=dr eggman,eggman"),
        work("马力欧", "super mario,mario kart,mario bros", "马力欧=super mario,mario|路易吉=?luigi|碧姬公主=princess peach|酷霸王=bowser|奇诺比奥=?toad|瓦力欧=wario|耀西=?yoshi"),
        work("塞尔达传说", "legend of zelda,zelda", "塞尔达=princess zelda,zelda"),
        work("最终幻想", "final fantasy,ff7", "蒂法=tifa lockhart,tifa|爱丽丝=aerith gainsborough,aerith|克劳德=cloud strife|萨菲罗斯=sephiroth|雷霆=?lightning|尤菲=yuffie"),
        work("街头霸王", "street fighter", "春丽=chun li,chunli|隆=?ryu|嘉米=cammy white,?cammy"),
        work("生化危机", "resident evil", "艾达·王=ada wong|里昂=leon s kennedy,leon kennedy|克莱尔=claire redfield|吉尔=jill valentine|威斯克=albert wesker,wesker"),
        work("漫威", "marvel", "蜘蛛侠=spider man,spiderman|钢铁侠=iron man,ironman|死侍=deadpool|灭霸=thanos|毒液=?venom"),
        work("DC", "dc comics", "蝙蝠侠=batman|超人=superman|哈莉·奎茵=harley quinn|小丑=?joker"),
        work("星球大战", "star wars", "达斯·维德=darth vader|尤达大师=master yoda,yoda|欧比旺=obi wan kenobi,obi wan"),
        work("哈利·波特", "harry potter", "哈利·波特=harry potter|赫敏=hermione granger,hermione|伏地魔=voldemort|邓布利多=dumbledore|斯内普=severus snape,?snape"),
        work("迪士尼", "disney", "米老鼠=mickey mouse|米妮=minnie mouse|唐老鸭=donald duck|高飞=?goofy|史迪奇=?stitch|艾莎=?elsa|雪宝=?olaf"),
        work("小马宝莉", "my little pony,mlp", "暮光闪闪=twilight sparkle|云宝黛西=rainbow dash|碧琪=pinkie pie|小蝶=fluttershy|苹果杰克=applejack|珍奇=?rarity|宇宙公主=princess celestia"),
        work("瑞克和莫蒂", "rick and morty", "瑞克=rick sanchez|莫蒂=morty smith,?morty"),
        work("玩具熊", "five nights at freddys,fnaf", "弗雷迪=freddy fazbear|弹簧陷阱=springtrap"),
        work("数码宝贝", "digimon", "亚古兽=agumon|迪路兽=gatomon"),
        work("女神异闻录", "persona 5,persona 4,persona 3", "雨宫莲=amamiya ren|高卷杏=takamaki ann|佐仓双叶=sakura futaba|新岛真=niijima makoto|摩尔加纳=?morgana|鸣上悠=narukami yu"),
        work("我的世界", "minecraft", "史蒂夫=?steve"),
        // 只写了 honkai 的，看不出是哪一部。
        work("崩坏", "honkai"),
    )

    private val BROAD = setOf("崩坏", "虚拟主播")

    /** 只留字母、数字和汉字，小写。`Ch'en`、`D.Va` 这种照样认。 */
    private fun key(text: String): String = text.lowercase(Locale.ROOT).filter(Char::isLetterOrDigit)

    private val works: Map<String, String> = buildMap { for (work in WORKS) for (name in work.names) put(key(name), work.label) }

    private val cast: Map<String, List<Entry>> = buildList {
        for (work in WORKS) for (line in work.cast.split('|').filter(String::isNotEmpty)) {
            val known = Known(line.substringBefore('='), work.label)
            val spellings = line.substringAfter('=').split(',')
            val sure = known.chinese.length >= SURE && spellings.any { !it.startsWith("?") }
            add(Entry(known, key(known.chinese), full = sure, risky = !sure))
            for (written in spellings) {
                val risky = written.startsWith('?')
                val words = written.removePrefix("?").split(' ')
                add(Entry(known, key(words.joinToString("")), full = words.size > 1 && !risky, risky = risky))
                if (words.size == 2) add(Entry(known, key(words[1] + words[0]), full = !risky, risky = risky))
            }
        }
    }.groupBy { it.key }

    /** 一共收了多少个角色。 */
    val size: Int get() = WORKS.sumOf { work -> work.cast.split('|').count(String::isNotEmpty) }

    private val HUMP = Regex("(?<=[a-z])(?=[A-Z])|(?<=[A-Z])(?=[A-Z][a-z])")
    private val OUTSIDE = Regex("[^\\p{L}\\p{N}'+.]+")
    private const val SURE = 4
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
    fun withoutWorks(parts: List<String>): List<String> {
        val left = ArrayList<String>()
        var at = 0
        while (at < parts.size) {
            val hit = (minOf(WIDEST, parts.size - at) downTo 1).firstOrNull { key(parts.subList(at, at + it).joinToString("")) in works }
            if (hit == null) left += parts[at]
            at += hit ?: 1
        }
        return left.ifEmpty { parts }
    }

    private val chineseWorks = (works.keys + WORKS.map { it.label }).filter { name -> name.any { it in '\u4e00'..'\u9fff' } }.distinct().sortedByDescending { it.length }

    /** 汉字连着写的（「绝区零女角色」），把里面的作品名抠掉。 */
    fun cutWorks(text: String): String = chineseWorks.fold(text) { left, name -> left.replace(name, "") }

    /**
     * 这个名字是谁。[name] 是去掉了训练参数的名字，[around] 是文件夹和仓库里提到的作品。认不准返回 null。
     * 出处对不上的不认：写着「原神」的仓库里的 robin 不会是星铁的知更鸟。
     */
    fun find(name: String, around: Set<String>): Known? {
        val words = words(name)
        if (words.isEmpty()) return null
        val whole = words.joinToString("")
        pick(cast[whole].orEmpty(), around, whole = true)?.let { return it }
        for (width in minOf(WIDEST, words.size) downTo 1) {
            val seen = (0..words.size - width).mapNotNull { at -> pick(cast[words.subList(at, at + width).joinToString("")].orEmpty(), around, whole = false) }.distinct()
            if (seen.isNotEmpty()) return seen.singleOrNull()
        }
        return null
    }

    private fun pick(entries: List<Entry>, around: Set<String>, whole: Boolean): Known? {
        // 只写了「崩坏」「虚拟主播」这种大类的，里面哪一部的角色都算对得上。
        fun here(entry: Entry) = around.any { it == entry.known.work || (it in BROAD && it in entry.known.work) }
        // 和作品同名的（索尼克、马力欧），名字里还有别的字时说的多半是作品：MarioKart64 不是马力欧的声音。
        val possible = if (whole) entries else entries.filter { it.full || it.key !in works }
        val sure = possible.filter(::here).ifEmpty { possible.filter { it.full || (whole && !it.risky && (around - BROAD).isEmpty()) } }
        return sure.map { it.known }.distinct().singleOrNull()
    }
}
