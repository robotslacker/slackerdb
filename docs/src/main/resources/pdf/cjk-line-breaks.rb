# frozen_string_literal: true

# asciidoctor-pdf 的 scripts=cjk 只在汉字和全角字符前插入断行点：不管标点避头尾（"，""）"会出现在行首），
# 也不允许在汉字与其后的英文之间断行。这里换成按中文排版习惯的断行规则，并顺带去掉源文件换行
# 在两个中文字符之间留下的空格。由 docs/pom.xml 的 <requires> 加载；只对设置了 scripts=cjk 的文档生效。
require 'asciidoctor-pdf'

module SlackerDbCjkLineBreaks
  CJK = '\u3000-\u30ff\p{Han}\uff00-\uffef'
  # 不能出现在行首 / 行尾的标点
  CLOSE = '，。、；：！？）》」』】〕〉％…—”’,.;:!?)\]}%\u200b\s'
  OPEN = '（《「『【〔〈“‘(\[{\u200b\s'
  Rx = /
    (?<=[#{CJK}])[ \n](?=[#{CJK}])                                        # 源文件换行留下的空格
    |
    (?<=[，。、；：！？）》」』】])[ \n]                                      # 全角标点之后的空格
    |
    (?:
      (?<=[^#{OPEN}])(?=[#{CJK}])(?=[^#{CLOSE}])                          # 中文字符之前
      |
      (?<=[#{CJK}])(?<=[^#{OPEN}])(?=(?:<[^>]*>)*[^#{CLOSE}<])            # 中文字符之后（跳过行内标签）
    )
    (?!(?:<[^>]*>)*&(?:gt|\#8217|\#8221|\#8230);)                         # 行首不放 > ’ ” …
    (?![^<>]*>)                                                           # 不在标签内部
  /x
end

converter = Asciidoctor::PDF::Converter
converter.send :remove_const, :CjkLineBreakRx
converter.const_set :CjkLineBreakRx, SlackerDbCjkLineBreaks::Rx
