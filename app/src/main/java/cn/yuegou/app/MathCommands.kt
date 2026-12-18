package cn.yuegou.app

/**
 * 公式渲染闸门使用的 LaTeX 命令白名单（命令名不带反斜杠，成员全部为纯 ASCII 字母）。
 *
 * 用途：TextMarkdown 用 `Regex("\\\\[a-zA-Z]+")` 从公式源码抽取命令后，按 `drop(1)` 的
 * 结果与 [allowedFormulaCommands] 比对；任一命令不在集合内即拒绝渲染并回退为源码显示。
 * 这是渲染前的安全闸门，不是“这些命令都一定能渲染”的保证。
 *
 * 来源：对 JLaTeXMath 0.2.0（ru.noties:jlatexmath-android:0.2.0）的 classes.jar 与 assets
 * 做静态盘点后取并集，再按 `[A-Za-z]+` 过滤、去重、排序：
 *  1. PredefMacros 的 `*_macro(s)` 方法名（类文件里 `AT` 是 `@` 的转义，恢复后非纯字母项已丢弃）；
 *  2. PredefinedCommands 静态注册表（含 `@@env` 等内部名，非纯字母项已丢弃）；
 *  3. PredefMacros 静态块通过 NewCommandMacro 追加的命令（operatorname、dfrac、tfrac、
 *     substack、text* 等）；
 *  4. PredefinedTeXFormulas 的预定义公式名（tanh、arg、implies、iff、land、lor、mid、top 等）；
 *  5. TeXSymbols.xml 的 `<Symbol name>` 与 TeXFormulaSettings.xml 的 symbol/text 名；
 *  6. TeXParser 特殊处理的 begin/end/left/right/cr/prime/mathnormal/backprime；
 *  7. 旧版 TextMarkdown.allowedCommands 的全部条目（含 sininfty、lvert、rvert）；
 *  8. 额外补充的 `tag`：JLaTeXMath 本身不支持，由 TextMarkdown 预处理后再交给渲染器。
 *
 * 显式排除可 I/O、执行代码或动态定义命令：
 *  jlmDynamic、jlmExternalFont、jlmXML、includegraphics、
 *  newcommand、renewcommand、providecommand、newenvironment、renewenvironment、
 *  makeatletter、makeatother、DeclareMathOperator、DeclareMathSizes、
 *  def、edef、gdef、xdef、let、csname、expandafter、catcode、special、directlua、
 *  input、include、write、read、openin、openout、usepackage、documentclass 等。
 *
 * 另外：0.2.0 不支持 \cancel、\color、\label、\ref、\eqref、\nonumber、\notag、
 * \textnormal、\bm、\overbracket、\underbracket 等命令，未列入本白名单。
 */
internal val allowedFormulaCommands: Set<String> =
    """
    AA AE Alpha Arrownot Arrowvert Bbb Bbbk Beta Big Bigg
    Biggl Biggr Bigl Bigr Box Bra Braket Bumpeq Cap Chi
    Cup Delta Diamond Doteq Downarrow Dstrok Epsilon Eta Finv Game
    Gamma GeoGebra H Hstrok Huge IJ Im Iota JLaTeXMath Join
    Kappa Ket L LARGE LCaron LaTeX Lambda Large Lbag Lcaron
    Leftarrow Leftrightarrow Lleftarrow Longleftarrow Longleftrightarrow Longmapsfrom Longmapsto Longrightarrow Lsh Mapsfrom
    Mapsfromchar Mapsto Mapstochar Mu Nu O OE Omega Omicron P
    Phi Pi Pr Psi Rbag Re Relbar Rho Rightarrow Roman
    Rrightarrow Rsh S Set Sigma Subset Supset T TStroke Tau
    Theta U Uparrow Updownarrow Upsilon Vdash Vert Vvdash Xi Ydown
    Yleft Yright Yup Zeta aa above abovewithdelims accent accentbis accentset
    acute ae aleph alpha amalg angle approx approxcolon approxcoloncolon approxeq
    arccos arccot arccsc arcsec arcsin arctan arg arrownot arrowvert ast
    asymp atop atopwithdelims b backepsilon backprime backsim backsimeq backslash backslashcr
    bangle bar baro barwedge bbslash because begin beta beth between
    bf bgcolor big bigbox bigcap bigcirc bigcup bigcurlyvee bigcurlywedge bigg
    biggl biggr biginterleave bigl bignplus bigodot bigoplus bigotimes bigparallel bigr
    bigsqcap bigsqcup bigstar bigtriangledown bigtriangleup biguplus bigvee bigwedge binampersand bindnasrepma
    binom blacklozenge blacksquare blacktriangle blacktriangledown blacktriangleleft blacktriangleright block bmod bold
    boldsymbol bot bowtie boxast boxbar boxbox boxbslash boxcircle boxdot boxed
    boxempty boxminus boxplus boxslash boxtimes brace bracevert brack breve bullet
    bumpeq c cal cap cdot cdotp cdots cedilla celsius centerdot
    cfrac char check checkmark chi choose circ circeq circlearrowleft circlearrowright
    circledS circledast circledcirc circleddash clap clrlap clubsuit colon colonapprox coloncolon
    coloncolonapprox coloncolonequals coloncolonminus coloncolonsim colonequals colonminus colonsim colorbox comma complement
    cong coprod copyright cos cosh cot coth cr csc csch
    cup curlyeqprec curlyeqsucc curlyvee curlyveedownarrow curlyveeuparrow curlywedge curlywedgedownarrow curlywedgeuparrow curvearrowleft
    curvearrowright cyrddot d dag dagger daleth dashv dbend dbinom ddag
    ddagger ddddot dddot ddot ddots definecolor deg degree delta det
    dfrac diagdown diagup diamond diamondsuit digamma dim displaystyle div divideontimes
    dot doteq doteqdot dotminus dotplus dots dotsb dotsc dotsi dotso
    doubleacute doublebarwedge doublebox doublecap doublecup downarrow downdownarrows downharpoonleft downharpoonright dstrok
    ell emptyset end epsilon eqcirc eqsim eqslantgtr eqslantless equals equalscolon
    equalscoloncolon equiv eta eth euro exists exp faculty fallingdotseq fatbslash
    fatsemi fatslash fbox fcolorbox fcscore fg fgcolor flat footnotesize forall
    frac frak frown gamma gcd ge genfrac geoprop geq geqq
    geqslant gets gg ggg gggtr gimel gnapprox gneq gneqq gnsim
    grave grkaccent gt gtrapprox gtrdot gtreqless gtreqqless gtrless gtrsim guillemotleft
    guillemotright guilsinglleft guilsinglright gvertneqq hat hbar hdots hdotsfor heartsuit hline
    hom hookleftarrow hookrightarrow hphantom hslash hspace hstrok huge hvspace hybull
    i iddots idotsint iff iiiint iiint iint ij imath impliedby
    implies in inf infty injlim inplus insertBreakMark int intercal interleave
    intertext iota it j jlatexmatharobase jlatexmathcedilla jlatexmathcumsub jlatexmathcumsup jlatexmathlapos jlatexmathring
    jlatexmathsharp jlmEuler jlmText jlmTextbf jlmTextit jlmTextitbf jmath joinrel k kappa
    ker kern l lVert lacc lambda land langle large lbag
    lbrace lbrack lcaron lceil ldotp ldots le leadsto left leftarrow
    leftarrowtail leftarrowtriangle leftbracket leftharpoondown leftharpoonup leftleftarrows leftparenthesis leftrightarrow leftrightarroweq leftrightarrows
    leftrightarrowtriangle leftrightharpoons leftrightsquigarrow leftslice leftthreetimes leq leqq leqslant lessapprox lessdot
    lesseqgtr lesseqqgtr lessgtr lesssim lfloor lg lgroup lhblk lhd lhook
    lightning lim liminf limits limsup ll llap llbracket llceil llcorner
    llfloor lll llless llparenthesis lmoustache ln lnapprox lneq lneqq lnot
    lnsim log longdiv longleftarrow longleftrightarrow longmapsfrom longmapsto longrightarrow looparrowleft looparrowright
    lor lozenge lq lrcorner lsqbrack lt ltimes lvert lvertneqq magnification
    maltese mapsfrom mapsfromchar mapsto mapstochar marker mathbb mathbf mathbin mathcal
    mathclap mathclose mathclrlap mathds mathfrak mathinner mathit mathllap mathnormal mathop
    mathopen mathord mathpunct mathrel mathring mathrlap mathrm mathscr mathsf mathsterling
    mathtt max mbox measuredangle medspace merge mho micro mid middle
    min minus minuscolon minuscoloncolon minuso mod models moo mp mu
    multicolumn multimap muskip nLeftarrow nLeftrightarrow nRightarrow nVDash nVdash nabla natural
    nbsp ncong ne nearrow neg negmedspace negthickspace negthinspace neq nexists
    ngeq ngeqq ngeqslant ngtr ni niplus nleftarrow nleftrightarrow nleq nleqq
    nleqslant nless nmid nnearrow nnwarrow nolimits normal normaldot normalsize not
    notin nparallel nplus nprec npreceq nrightarrow nshortmid nshortparallel nsim nsubseteq
    nsubseteqq nsucc nsucceq nsupseteq nsupseteqq ntriangleleft ntrianglelefteq ntrianglelefteqslant ntriangleright ntrianglerighteq
    ntrianglerighteqslant nu nvDash nvdash nwarrow o obar oblong obslash odot
    oe og ogonek ogreaterthan oint oldstylenums olessthan omega omicron ominus
    operatorname oplus oslash otimes ovalbox ovee over overbrace overbrack overleftarrow
    overleftrightarrow overline overparen overrightarrow overset overwithdelims owedge owns parallel parr
    partial perp phantom phi pi pitchfork plus pm pmod pod
    polishlcross prec precapprox preccurlyeq preceq precnapprox precneqq precnsim precsim prescript
    prime prod projlim propto psi qquad quad questeq question questiondown
    r rVert racc raisebox rangle ratio rbag rbrace rbrack rceil
    reflectbox relbar resizebox restriction rfloor rgroup rhd rho rhook right
    rightarrow rightarrowtail rightarrowtriangle rightharpoondown rightharpoonup rightleftarrows rightleftharpoons rightrightarrows rightslice rightsquigarrow
    rightthreetimes risingdotseq rlap rm rmoustache roman romannumeral rotatebox rq rrbracket
    rrceil rrfloor rrparenthesis rsqbrack rtimes rule rvert sc scalebox scriptscriptstyle
    scriptsize scriptstyle searrow sec sech semicolon setminus sf sfrac shadowbox
    sharp shortdownarrow shortleftarrow shortmid shortparallel shortrightarrow shortuparrow shoveleft shoveright sideset
    sigma sim simcolon simcoloncolon simeq sin sinh sininfty size slash
    slashdel small smallfrown smallfrowneq smallint smallsetminus smallsmile smash smile spadesuit
    spbreve spcheck spdddot spddot spdot sphat sphericalangle sptilde sqcap sqcup
    sqrt sqrtsign sqsubset sqsubseteq sqsupset sqsupseteq square ss ssearrow sslash
    sswarrow st stackbin stackrel star subset subseteq subseteqq subsetneq subsetneqq
    subsetplus subsetpluseq substack succ succapprox succcurlyeq succeq succnapprox succneqq succnsim
    succsim sum sup supset supseteq supseteqq supsetneq supsetneqq supsetplus supsetpluseq
    surd surdsign swarrow t tStroke tag talloblong tan tanh tau
    tbinom tcaron text textampersand textapos textbf textcircled textcolor textdbend textdollar
    textemdash textendash texteuro textfractionsolidus textit textminus textmu textnormaldot textpercent textpertenthousand
    textperthousand textregistered textrm textsc textsf textstyle textsubscript textsuperscript texttt tfrac
    therefore theta thickapprox thicksim thickspace thinspace tie tilde times tiny
    to top triangle triangledown triangleleft trianglelefteq trianglelefteqslant triangleq triangleright trianglerighteq
    trianglerighteqslant tt twoheadleftarrow twoheadrightarrow u uhblk ulcorner underaccent underbrace underbrack
    underleftarrow underleftrightarrow underline underparen underrightarrow underscore underset undertilde unlhd unrhd
    uparrow updownarrow upharpoonleft upharpoonright uplus upsilon upuparrows urcorner v vDash
    varDelta varGamma varLambda varOmega varPhi varPi varPsi varSigma varTheta varUpsilon
    varXi varbigcirc varcurlyvee varcurlywedge varepsilon varinjlim varkappa varliminf varlimsup varnothing
    varoast varobar varobslash varocircle varodot varogreaterthan varolessthan varominus varoplus varoslash
    varotimes varovee varowedge varphi varpi varprojlim varpropto varrho varsigma varsubsetneq
    varsubsetneqq varsupsetneq varsupsetneqq vartheta vartimes vartriangle vartriangleleft vartriangleright vdash vdots
    vec vee veebar vert vphantom vspace wedge widehat widetilde with
    wp wr xi xleftarrow xrightarrow yen zeta
    """.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }.toSortedSet()

/**
 * 判断命令名是否在白名单内；`name` 可带可不带一个前导反斜杠（如 `frac` 或 `\frac`）。
 * 空串、含多余字符或不在白名单中的名字都返回 false。
 */
internal fun isAllowedFormulaCommand(name: String): Boolean =
    name.removePrefix("\\") in allowedFormulaCommands
