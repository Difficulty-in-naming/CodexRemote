package studio.minigames.codexremote;

import android.graphics.Typeface;
import android.net.Uri;
import android.text.*;
import android.text.method.LinkMovementMethod;
import android.text.style.*;
import android.view.*;
import android.widget.*;
import org.commonmark.node.*;
import org.commonmark.parser.Parser;
import org.commonmark.ext.gfm.tables.TableBlock;
import org.commonmark.ext.gfm.tables.TableCell;
import org.commonmark.ext.gfm.tables.TableHead;
import org.commonmark.ext.gfm.tables.TablesExtension;
import org.commonmark.ext.gfm.strikethrough.*;
import java.util.ArrayList;
import java.util.Arrays;

final class Markup {
    private final NativeUi ui;
    private final Parser parser=Parser.builder().extensions(Arrays.asList(
            TablesExtension.create(),StrikethroughExtension.create())).build();

    Markup(NativeUi ui) { this.ui=ui; }

    private TextView paragraph(SpannableStringBuilder body) {
        TextView v=ui.text("",ui.font,0xffdfdfdf);
        // Paint behind the laid-out lines instead of turning long paths into unbreakable spans.
        for (TypefaceSpan code:body.getSpans(0,body.length(),TypefaceSpan.class)) {
            int from=body.getSpanStart(code), to=body.getSpanEnd(code);
            LineBackgroundSpan background=(canvas,paint,left,right,top,base,bottom,text,start,end,line)->{
                Layout layout=v.getLayout();
                float a=from<=start?layout.getLineLeft(line):layout.getPrimaryHorizontal(from);
                float b=to>=end?layout.getLineRight(line):layout.getPrimaryHorizontal(to);
                float radius=ui.dp(4);
                int original=paint.getColor();
                paint.setColor(0xff2d2f32);
                canvas.drawRoundRect(Math.min(a,b)-ui.dp(2),base+paint.ascent(),
                        Math.max(a,b)+ui.dp(2),base+paint.descent(),radius,radius,paint);
                paint.setColor(original);
            };
            body.setSpan(background,from,to,Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        v.setText(body);
        Views.lineHeight(v,1.60f);
        v.setTextIsSelectable(true);
        v.setMovementMethod(LinkMovementMethod.getInstance());
        if (body.getSpans(0,body.length(),WebLink.class).length>0)
            v.setOnTouchListener(new LinkTouch(v));
        v.setLinkTextColor(0xff36acff);
        return v;
    }

    void render(LinearLayout box,String source,boolean links) {
        render(box,source,links,"");
    }

    void render(LinearLayout box,String source,boolean links,String stamp) {
        box.removeAllViews();
        if (source.isEmpty()) return;
        Node doc=parser.parse(source);
        for (Node block=doc.getFirstChild();block!=null;block=block.getNext()) {
            Node content=block.getFirstChild();
            if (links && block instanceof Paragraph && content instanceof org.commonmark.node.Image
                    && content.getNext()==null) {
                String key=((org.commonmark.node.Image)content).getDestination();
                if (ChatMedia.valid(key)) {
                    SpannableStringBuilder label=new SpannableStringBuilder();
                    visit(content,label,false);
                    ui.media.add(box,key,label.toString());
                    continue;
                }
            }
            View view;
            if (block instanceof TableBlock) view=table(block,links,false);
            else if (block instanceof ThematicBreak) {
                ui.space(box,12);
                ui.divider(box,0);
                ui.space(box,24);
                continue;
            } else {
                SpannableStringBuilder body=new SpannableStringBuilder();
                visit(block,body,links);
                if (body.length()==0) continue;
                if (block.getNext()==null && block instanceof Paragraph && !stamp.isEmpty()) {
                    int start=body.length();
                    body.append("   ").append(stamp);
                    body.setSpan(new ForegroundColorSpan(Views.MUTED),start,body.length(),Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                    body.setSpan(new RelativeSizeSpan(.86f),start,body.length(),Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                }
                TextView v=paragraph(body);
                if (block instanceof FencedCodeBlock || block instanceof IndentedCodeBlock) {
                    if (body.charAt(body.length()-1)=='\n') body.delete(body.length()-1,body.length());
                    v.setText(body);
                    v.setTypeface(Typeface.MONOSPACE);
                    v.setTextSize(Math.max(12,ui.font*.86f));
                    Views.lineHeight(v,1.65f);
                    v.setPadding(ui.dp(20),0,ui.dp(20),ui.dp(16));
                    HorizontalScrollView scroll=new HorizontalScrollView(ui.a);
                    scroll.addView(v);
                    LinearLayout code=ui.column();
                    code.setBackground(ui.outlined(0xff282a2d,0xff303235,18));
                    String info=block instanceof FencedCodeBlock?((FencedCodeBlock)block).getInfo():"";
                    String label=info==null || info.isEmpty() || info.equals("text")?"纯文本":info;
                    TextView language=ui.text("‹/›   "+label,Math.max(12,ui.font-1),0xffdfdfdf);
                    LinearLayout tools=ui.row();
                    tools.setPadding(ui.dp(20),ui.dp(6),ui.dp(7),ui.dp(6));
                    ui.flex(tools,language);
                    ImageView wrap=ui.inlineTool(R.drawable.ic_wrap,"启用自动换行",()->{
                        boolean enabled=v.getMaxWidth()==Integer.MAX_VALUE;
                        v.setMaxWidth(enabled?scroll.getWidth():Integer.MAX_VALUE);
                        scroll.scrollTo(0,0);
                        View button=tools.getChildAt(1);
                        button.setContentDescription(enabled?"停用自动换行":"启用自动换行");
                        button.setTooltipText(button.getContentDescription());
                    });
                    v.setMaxWidth(Integer.MAX_VALUE);
                    tools.addView(wrap);
                    tools.addView(ui.inlineTool(R.drawable.ic_copy,"复制代码",()->ui.copy("代码",body.toString())));
                    code.addView(tools,Views.FILL,Views.FIT);
                    code.addView(scroll,Views.FILL,Views.FIT);
                    view=code;
                } else {
                    v.setLetterSpacing(.018f);
                    if (block instanceof BlockQuote) {
                        v.setTextColor(0xffbbbbbb);
                        ui.pad(v,0,2);
                    }
                    if (block instanceof Heading) v.setLineSpacing(0,1f);
                    view=v;
                }
            }
            LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(Views.FILL,Views.FIT);
            if (block instanceof Heading && block.getPrevious()!=null) lp.topMargin=ui.dp(4);
            if (block.getNext()!=null) lp.bottomMargin=ui.dp(block instanceof Heading?8:block instanceof Paragraph?19:16);
            box.addView(view,lp);
        }
    }

    private View table(Node block,boolean links,boolean expanded) {
        TableLayout table=new TableLayout(ui.a);
        StringBuilder copy=new StringBuilder();
        ArrayList<Integer> widths=new ArrayList<>();
        android.graphics.Paint rule=new android.graphics.Paint();
        rule.setStrokeWidth(Math.max(1,ui.dp(.65f)));
        for (Node part=block.getFirstChild();part!=null;part=part.getNext()) {
            boolean header=part instanceof TableHead;
            for (Node row=part.getFirstChild();row!=null;row=row.getNext()) {
                if (copy.length()>0) copy.append('\n');
                TableRow cells=new TableRow(ui.a) {
                    protected void dispatchDraw(android.graphics.Canvas canvas) {
                        super.dispatchDraw(canvas);
                        if (getTop()>0) {
                            rule.setColor(getTop()==table.getChildAt(0).getHeight()?0xff3d3f42:0xff25272a);
                            canvas.drawLine(0,0,getWidth(),0,rule);
                        }
                    }
                };
                for (Node cell=row.getFirstChild();cell!=null;cell=cell.getNext()) {
                    int col=cells.getChildCount();
                    SpannableStringBuilder value=new SpannableStringBuilder();
                    visit(cell,value,links);
                    if (col>0) copy.append('\t');
                    copy.append(value.toString().replace("\ufffc\u00a0",""));
                    TextView v=paragraph(value);
                    v.setTextSize(Math.max(12,ui.font*.86f));
                    Views.lineHeight(v,1.75f);
                    int pad=header?7:10;
                    v.setPadding(0,ui.dp(pad),cell.getNext()==null?0:ui.dp(16),ui.dp(pad));
                    v.setMinimumHeight(ui.dp(header?30:41));
                    TableCell.Alignment alignment=((TableCell)cell).getAlignment();
                    int gravity=alignment==TableCell.Alignment.RIGHT?Gravity.END:
                            alignment==TableCell.Alignment.CENTER?Gravity.CENTER_HORIZONTAL:Gravity.START;
                    v.setGravity(gravity|Gravity.CENTER_VERTICAL);
                    if (header) {
                        v.setTypeface(Typeface.DEFAULT_BOLD);
                        v.setTextIsSelectable(false);
                        v.setMovementMethod(null);
                        v.setTooltipText("表格操作");
                        v.setOnClickListener(ignored->{
                            Views.Sheet menu=ui.new Sheet("表格操作","取消",.55f);
                            menu.item("复制表格","",R.drawable.ic_copy,false,()->ui.copy("表格",copy.toString()));
                            if (!expanded) menu.item("展开表格","",R.drawable.ic_expand,false,()->{
                                Views.Sheet sheet=ui.new Sheet("表格","关闭",.95f,1080);
                                sheet.body.addView(table(block,links,true),Views.FILL,Views.FIT);
                                sheet.show();
                            });
                            menu.show();
                        });
                    }
                    if (col==widths.size()) widths.add(ui.dp(expanded?160:130));
                    int natural=(int)Math.ceil(Layout.getDesiredWidth(value,v.getPaint()))+ui.dp(cell.getNext()==null?12:24);
                    widths.set(col,Math.max(widths.get(col),Math.min(ui.dp(expanded?420:260),natural)));
                    cells.addView(v);
                }
                table.addView(cells);
            }
        }
        HorizontalScrollView scroll=new HorizontalScrollView(ui.a) {
            @Override protected void onMeasure(int w,int h) {
                int ideal=0;
                for (int width:widths) ideal+=width;
                int target=Math.max(MeasureSpec.getSize(w),expanded?ideal:ui.dp(110)*widths.size());
                int used=0;
                for (int col=0;col<widths.size();col++) {
                    int column=col==widths.size()-1?target-used:Math.round((float)widths.get(col)*target/ideal);
                    used+=column;
                    for (int i=0;i<table.getChildCount();i++) {
                        TextView cell=(TextView)((TableRow)table.getChildAt(i)).getChildAt(col);
                        if (cell!=null && cell.getMaxWidth()!=column) cell.setWidth(column);
                    }
                }
                super.onMeasure(w,h);
            }
        };
        scroll.addView(table);
        return scroll;
    }

    private abstract static class BlueLink extends ClickableSpan {
        public void updateDrawState(TextPaint paint) {
            paint.setColor(0xff36acff);
            paint.setUnderlineText(false);
        }
    }

    private final class WebLink extends BlueLink {
        final Uri url;
        WebLink(Uri url) { this.url=url; }
        public void onClick(View v) { ui.browse(url); }
    }

    // Intercept only web spans. Leave ordinary text selection and parent scrolling intact.
    private final class LinkTouch implements View.OnTouchListener {
        TextView text;
        final int slop;
        float x,y;
        WebLink pressed;
        boolean tracking;
        final Runnable hold=()->{
            if (pressed==null || !text.isShown()) return;
            Uri url=pressed.url;
            pressed=null;
            text.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
            WebPage.menu(ui,url,null);
        };

        LinkTouch(TextView view) {
            text=view;
            slop=ViewConfiguration.get(ui.a).getScaledTouchSlop();
        }

        public boolean onTouch(View v,MotionEvent event) {
            int action=event.getActionMasked();
            if (action==MotionEvent.ACTION_DOWN) {
                x=event.getX();
                y=event.getY();
                Layout layout=text.getLayout();
                if (layout==null) return false;
                int offset=text.getOffsetForPosition(x,y);
                int row=layout.getLineForOffset(offset);
                float pos=x-text.getTotalPaddingLeft()+text.getScrollX();
                if (pos<layout.getLineLeft(row) || pos>layout.getLineRight(row)) return false;
                WebLink[] hits=((Spanned)text.getText()).getSpans(offset,offset,WebLink.class);
                if (hits.length==0) return false;
                pressed=hits[0];
                tracking=true;
                v.postDelayed(hold,ViewConfiguration.getLongPressTimeout());
            }
            if (!tracking) return false;
            if (action==MotionEvent.ACTION_UP || action==MotionEvent.ACTION_CANCEL ||
                    action==MotionEvent.ACTION_POINTER_DOWN || Math.abs(event.getX()-x)>slop || Math.abs(event.getY()-y)>slop) {
                v.removeCallbacks(hold);
                if (action==MotionEvent.ACTION_UP && pressed!=null) pressed.onClick(v);
                pressed=null;
                tracking=action!=MotionEvent.ACTION_UP && action!=MotionEvent.ACTION_CANCEL;
            }
            return true;
        }
    }

    private void link(SpannableStringBuilder b,int start,String key) {
        final int icon;
        final BlueLink span;
        if (key.matches("#doc-\\d{1,18}-\\d{1,9}")) {
            icon=R.drawable.ic_file;
            span=new BlueLink(){ public void onClick(View v) { ui.document(key); } };
        } else if (key.matches("#file-\\d{1,18}-\\d{1,9}")) {
            icon=R.drawable.ic_file;
            span=new BlueLink(){ public void onClick(View v) { ui.media.saveFile(key); } };
        } else if (ChatMedia.valid(key)) {
            icon=R.drawable.ic_images;
            String label=b.subSequence(start,b.length()).toString();
            span=new BlueLink(){
                public void onClick(View v) { ui.media.open(key,label,key.startsWith("#video-")); }
            };
        } else if (key.matches("(?i)(?:[a-z]:)?/(?!/).+\\.(?:exe|json)")) {
            boolean json=key.toLowerCase(java.util.Locale.ROOT).endsWith(".json");
            icon=json?R.drawable.ic_braces:R.drawable.ic_file;
            span=new BlueLink(){
                public void onClick(View v) { ui.toast(json?"请在电脑端打开此文件":"请在电脑端打开此程序"); }
            };
        } else {
            Uri url=WebPage.address(key);
            if (url==null) return;
            String host=url.getHost();
            icon="github.com".equalsIgnoreCase(host) || "www.github.com".equalsIgnoreCase(host)
                    ? R.drawable.ic_github : R.drawable.ic_link;
            span=new WebLink(url);
        }
        int blue=0xff36acff;
        b.insert(start,"\ufffc\u00a0");
        b.setSpan(new ImageSpan(ui.glyph(icon,ui.font,blue),ImageSpan.ALIGN_BASELINE),
                start,start+1,Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        b.setSpan(span,start,b.length(),Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
    }

    private void visit(Node n,SpannableStringBuilder b,boolean links) {
        int start=b.length();
        if (n instanceof Text) b.append(((Text)n).getLiteral());
        else if (n instanceof SoftLineBreak || n instanceof HardLineBreak) b.append('\n');
        else if (n instanceof Code) b.append(((Code)n).getLiteral());
        else if (n instanceof FencedCodeBlock) b.append(((FencedCodeBlock)n).getLiteral());
        else if (n instanceof IndentedCodeBlock) b.append(((IndentedCodeBlock)n).getLiteral());
        int number=n instanceof OrderedList ? ((OrderedList)n).getStartNumber() : 0;
        for (Node child=n.getFirstChild();child!=null;child=child.getNext()) {
            if (child instanceof Block && child!=n.getFirstChild()) b.append('\n');
            if (child instanceof ListItem) b.append(n instanceof OrderedList ? (number++)+". " : "•  ");
            visit(child,b,links);
        }
        if (b.length()==start) return;
        Object style=null;
        if (n instanceof StrongEmphasis || n instanceof Heading) style=new StyleSpan(Typeface.BOLD);
        if (n instanceof Heading) {
            int level=((Heading)n).getLevel();
            float size=level==1?1.43f:level==2?1.25f:1.1f;
            b.setSpan(new RelativeSizeSpan(size),start,b.length(),Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        if (n instanceof Emphasis) style=new StyleSpan(Typeface.ITALIC);
        if (n instanceof Strikethrough) style=new StrikethroughSpan();
        if (n instanceof Code) {
            style=new TypefaceSpan("monospace");
            b.setSpan(new RelativeSizeSpan(.93f),start,b.length(),Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        if (n instanceof BlockQuote) style=new QuoteSpan(0xff666666);
        if (n instanceof ListItem) style=new LeadingMarginSpan.Standard(ui.dp(4),ui.dp(23));
        if (n instanceof org.commonmark.node.Link && links)
            link(b,start,((org.commonmark.node.Link)n).getDestination());
        if (style!=null) b.setSpan(style,start,b.length(),Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
    }
}
