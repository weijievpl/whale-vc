/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

/**
 * 角色、作品和声线的读音（纯 JVM）。只收词表里真用到的字，事先在电脑上排好、逐个看过，手机上不猜、不联网。
 *
 * 一个字平时只有一种读法；在哪个名字里读得不一样（八重神子的「重」），写在 [SPECIAL] 里，常有人读错的两种都认。
 */
internal object NameReadings {
    /** 读音在前，读这个音的字跟在后面。 */
    private const val TABLE =
        "a阿 ai哀埃爱艾 an安岸庵暗案 ang昂 ao傲奥 ba八巴芭霸 bai白百 ban伴半坂扳斑板班绊 bang邦 bao保宝爆 bei北悲被贝 ben本 beng崩 bi俾彼比碧笔臂 bian变蝙辨边鞭 biao标表 bie别 bin宾 bing兵冰柄病 bo伯勃博卜播柏泊波狛 bu不布步部 " +
        "cai彩才菜 can惨 cang仓苍 cao操草 cha刹叉查茶 chan产禅 chang唱常长 chao潮超 che澈 chen沉陈 cheng丞城成橙澄秤 chi持炽赤 chong冲虫 chou丑紬 chu出初雏 chuan传川船 chuang创床 chui吹槌锤 chun春椿 ci刺慈次磁茨雌 " +
        "cong从 cou凑 cui翠脆萃 cun村 da大妲打达 dai代带待戴袋黛 dan丹但旦淡蛋 dang宕档 dao刀岛盗道 de德的 deng灯等邓 di低地帝敌笛蒂迪 dian电甸钿 diao吊雕 die蝶谍迭 ding丁碇钉锭 dong东冬冻动咚鸫 dou兜斗豆 du度杜毒渡独都 dui对 " +
        "dun敦楯顿 duo哆多朵 e俄厄娥恶鳄鹅 en恩 er二儿尔耳 fa发法珐罚 fan凡反幡番翻返饭 fang方芳访 fei妃斐狒绯翡菲飞 fen分芬 feng丰凤封枫锋风 fu伏夫富弗敷服浮福符芙蝠 ga噶 gai盖 gan甘 gang冈刚纲钢 gao告搞高 ge哥戈格歌葛 gen根艮 geng更 " +
        "gong公宫工 gou狗篝 gu古姑孤故谷骨 guai怪 guan冠 guang光广 gui傀归桂鬼龟 gun滚 guo国果过 ha哈 hai亥孩海 han寒汉韩 hang航 hao号好豪 he合呵和荷诃贺赫鹤 hei嘿黑 heng亨恒 hong红虹轰鸿 hou厚后 hu乎壶户护槲狐瑚胡虎蝴 " +
        "hua化华滑画花话 huai坏 huan幻欢 huang煌皇簧荒黄 hui回彗惠灰绘辉 hun浑魂 huo伙活火藿霍 ji击吉基姬寄己忌机棘祭积稽纪骥 jia伽佳加嘉夹家珈贾 jian兼剑坚建监简箭见鉴键间 jiang僵将江讲酱 jiao娇椒焦角 jie介劫姐戒捷杰洁界街解 jin今堇津瑾进金 " +
        "jing井京景精镜阱静 jiu久九玖酒 ju具剧居巨菊锯鞠驹 juan卷 jue绝蕨觉 jun军君 ka卡喀 kai凯开 kan坎 ke克刻可嗑客柯珂科 ken肯 kong空 kou口 ku库苦酷骷 kua夸 kuan宽 kuang狂 kui奎葵蝰 kun昆 la啦拉菈蜡辣 lai来濑莱赖 " +
        "lan兰懒蓝 lang朗浪狼郎 lao劳唠姥老 le乐勒 lei儡类蕾雷 leng冷 li丽利力李栗梨狸理璃砾离立笠莉里 lian廉恋涟炼联莲连镰 liang两亮凉良 liao聊 lie列烈猎 lin临凛林燐琳霖 ling令伶凌岭澪灵玲绫菱铃零 liu六柳流琉 long泷隆龙 lou漏髅 " +
        "lu卢录璐禄路陆露鲁鹿 luan乱 lun伦论轮 luo洛罗萝落螺 lv吕律旅绿 ma妈玛码马 mai麦 man慢曼漫 mao冒帽昴毛猫茂 mei妹梅美 men门 meng梦盟萌蒙 mi咪弥祢米蜜迷 mian绵面 miao妙苗 mie灭 min敏民 ming冥名命明溟铭鸣 miu缪 mo摩末磨莫魔默 " +
        "mou牟 mu姆慕暮木牡目睦 na娜纳那雫 nai乃奈奶耐 nan南男 nei内 neng能 ni妮尼拟泥霓 nian年 niang娘 niao鸟 ning凝宁 niu牛 nong浓 nu奴弩怒 nuo傩糯诺 nv女 ou欧 pa帕怕 pai派 pang旁 pao泡炮 pei佩配 pi毗毘痞皮 " +
        "piao漂 pie撇 ping平苹萍 po泼破魄 pu普浦 qi七企器奇契妻岐崎旗期栖气琪祈绮骑齐 qia恰 qian前千浅茜钳 qiang枪腔蔷 qiao乔巧悄桥 qie切 qin亲沁琴芹 qing卿晴清轻青 qiong穹 qiu丘球秋 qu区曲 quan全圈拳泉犬 que雀 ran染然蚺 " +
        "rang让 rao饶 ren人仁任刃忍 ri日 rong熔融 rou柔肉 ru儒入 ruan软阮 rui叡瑞芮 run润 ruo若 sa撒萨 sai塞赛 san三伞散 sang嗓桑 se瑟色 sen森 sha沙砂纱莎裟鲨 shan善山珊闪 shang上尚裳 shao少 she射涉社舌蛇 " +
        "shen深甚申神身 sheng圣声生胜 shi世事什使侍十史士始实室尸市师式施时氏狮矢石诗辻食 shou兽守寿手 shu书叔属数术束树熟鼠 shuai衰 shuang双爽 shui水 shun瞬 shuo说 si丝司嗣四寺思斯死 song松送 su宿素苏速 sui穗髓 sun孙 suo索锁 ta塔 " +
        "tai台太泰 tan弹探炭 tang唐堂汤糖 tao桃涛 te特 teng藤 ti提笹缇锑 tian天甜田 tiao条 tie铁 ting亭停汀霆 tong桐樋童通 tou头透 tu兔土屠徒荼 tuan团 tui推腿 tun吞囤豚 tuo托拓陀 wa哇娃瓦蛙 wan万丸婉晚湾玩 wang忘旺望汪王 " +
        "wei卫危唯威尾未畏维蔚薇 wen文温闻雯 wo我沃涡窝蜗 wu乌五勿吾呜屋巫悟无武物舞雾 xi喜夕希惜戏昔汐洗熙西 xia下侠夏瑕遐霞 xian仙先宪弦线贤闲限险陷 xiang向响想相祥箱翔象香 xiao咲宵小枭消硝笑霄魈 xie械洩蟹谢 xin信心新辛 xing型性星杏行 xiong熊雄 " +
        "xiu修朽秀 xu戌虚须 xuan漩玄绚 xue学雪 xun巡薰 ya亚哑娅牙芽雅鸦鸭 yan厌岩彦演炎烟焰焱盐眼砚艳言 yang扬洋秧羊阳 yao妖摇曜爻瑶耀药要遥 ye业也叶夜椰液爷耶野鵺 yi一义乙亿以仪伊依医异意易猗衣逸 yin吟因寅茵银音 ying影樱英荧莺萤鹰 yong勇慵永用 " +
        "you优又友右尤幽忧悠有柚油游祐釉鼬 yu域宇屿御愈浴狱玉羽语込郁雨驭鱼 yuan元原园圆渊源远院鸢 yue月粤约 yun云运 zai哉 zan赞 zang葬藏 zao早灶藻 ze泽 zhan战栈 zhang杖章账 zhao兆朝 zhe哲折者 zhen侦榛珍真贞 zheng征正 " +
        "zhi之凪志智枝止治直知织职致芷蜘质 zhong中冢终重钟 zhou周咒宙洲粥舟 zhu主助朱渚猪珠竹蛛 zhuan转 zhui椎 zhuo浊 zi兹子字梓紫自 zong总惣 zou奏诹走 zuan钻 zui嘴最 zuo佐左座"

    /** 这几个名字不照上面读。 */
    private const val SPECIAL =
        "八重神子=ba chong shen zi,ba zhong shen zi|重云=chong yun,zhong yun|重音Teto=chong yin teto,zhong yin teto|茜特菈莉=xi te la li,qian te la li|百夫长=bai fu zhang|" +
        "十四行诗=shi si hang shi,shi si xing shi|安柏=an bo,an bai|柏妮思=bo ni si,bai ni si|刻俄柏=ke e bo,ke e bai|漂泊者=piao bo zhe,piao po zhe|" +
        "朝香果林=zhao xiang guo lin,chao xiang guo lin|三鹰朝=san ying zhao,san ying chao|吉尔伽美什=ji er jia mei shi,ji er jia mei shen|缪尔赛思=miu er sai si,mou er sai si|" +
        "椎名立希=zhui ming li xi,chui ming li xi|弹簧陷阱=tan huang xian jing,dan huang xian jing|角楯花凛=jiao dun hua lin,jiao shun hua lin|" +
        "长夜月=chang ye yue,zhang ye yue|鹿野院平藏=lu ye yuan ping zang,lu ye yuan ping cang|音乐=yin yue|角色=jue se,jiao se|重返未来：1999=chong fan wei lai 1999|" +
        "重返未来1999=chong fan wei lai 1999|重返未来=chong fan wei lai|弹丸论破=dan wan lun po"

    private val sounds: Map<Char, String> = buildMap {
        for (group in TABLE.split(' ')) {
            val sound = group.takeWhile { it in 'a'..'z' }
            for (char in group.drop(sound.length)) put(char, sound)
        }
    }

    private val special: Map<String, List<String>> = SPECIAL.split('|').associate { it.substringBefore('=') to it.substringAfter('=').split(',') }

    /** 一个名字怎么读，一个字一段；认不得其中哪个字，就不给。夹着的英文算一段，分隔的点不算。 */
    fun of(name: String): List<List<String>> {
        special[name]?.let { ways -> return ways.map { it.split(' ') } }
        val parts = ArrayList<String>()
        var latin = ""
        for (char in name.lowercase()) {
            if (char in 'a'..'z' || char in '0'..'9') {
                latin += char
                continue
            }
            if (latin.isNotEmpty()) parts += latin
            latin = ""
            if (char.isLetter()) parts += sounds[char] ?: return emptyList()
        }
        if (latin.isNotEmpty()) parts += latin
        return if (parts.isEmpty()) emptyList() else listOf(parts)
    }

    /** 拿来比对的拼法：ü 打成 v 还是 u 都算一样。 */
    fun fold(latin: String): String = latin.replace('ü', 'v').replace("lv", "lu").replace("nv", "nu")
}
