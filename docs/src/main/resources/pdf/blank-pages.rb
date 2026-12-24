# frozen_string_literal: true

# 双面印刷时，为了让每章从右页开始会插入空白页。asciidoctor-pdf 照样给空白页印页眉页脚，
# 这里去掉。由 docs/pom.xml 的 <requires> 加载。
require 'asciidoctor-pdf'

module SlackerDbBlankPages
  def ink_running_content periphery, *args
    blank = (1..page_count).select {|number| state.pages[number - 1].empty? }
    @disable_running_content[periphery].merge blank
    super
  end
end

Asciidoctor::PDF::Converter.prepend SlackerDbBlankPages
