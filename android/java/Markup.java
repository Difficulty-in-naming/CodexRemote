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
import org.commonmark.ext.gfm.tables.TableHead;
import org.commonmark.ext.gfm.tables.TablesExtension;
import org.commonmark.ext.gfm.strikethrough.*;
import java.util.Arrays;

final class Markup {
    private final NativeUi ui;
    private final Parser parser=Parser.builder().extensions(Arrays.asList(
            TablesExtension.create(),StrikethroughExtension.create())).build();

    Markup(NativeUi ui) { this.ui=ui; }

    private TextView paragraph(CharSequence body) {
        TextView v=ui.text(body,ui.font,0xffeeeeee);
        Views.lineHeight(v,1.60f);
        v.setTextIsSelectable(true);
        v.setMovementMethod(LinkMovementMethod.getInstance());
        if (body instanceof Spanned && ((Spanned)body).getSpans(0,body.length(),WebLink.class).length>0)
            v.setOnTouchListener(new LinkTouch(v));
        v.setLinkTextColor(0xff36acff);
        return v;
    }

    void render(LinearLayout box,String source,boolean links) {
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
            if (block instanceof TableBlock) view=table(block,links);
            else if (block instanceof ThematicBreak) {
                ui.divider(box,0);
                continue;
            } else {
                SpannableStringBuilder body=new SpannableStringBuilder();
                visit(block,body,links);
                if (body.length()==0) continue;
                TextView v=paragraph(body);
                if (block instanceof FencedCodeBlock || block instanceof IndentedCodeBlock) {
                    v.setTypeface(Typeface.MONOSPACE);
                    v.setTextSize(Math.max(12,ui.font*.93f));
                    Views.lineHeight(v,1.55f);
                    ui.pad(v,13,13);
                    HorizontalScrollView scroll=new HorizontalScrollView(ui.a);
                    scroll.setBackground(ui.rounded(0xff222222,12));
                    scroll.addView(v);
                    view=scroll;
                } else {
                    if (block instanceof BlockQuote) {
                        v.setTextColor(0xffbbbbbb);
                        ui.pad(v,0,2);
                    }
                    if (block instanceof Heading) v.setLineSpacing(0,1f);
                    view=v;
                }
            }
            LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(Views.FILL,Views.FIT);
            if (block instanceof Heading && block.getPrevious()!=null) lp.topMargin=ui.dp(7);
            lp.bottomMargin=block.getNext()!=null?ui.dp(block instanceof Heading?10:13):0;
            box.addView(view,lp);
        }
    }

    private View table(Node block,boolean links) {
        TableLayout table=new TableLayout(ui.a);
        table.setStretchAllColumns(true);
        android.graphics.Paint rule=new android.graphics.Paint();
        rule.setColor(0xff414141);
        rule.setStrokeWidth(Math.max(1,ui.dp(.65f)));
        for (Node part=block.getFirstChild();part!=null;part=part.getNext()) {
            for (Node row=part.getFirstChild();row!=null;row=row.getNext()) {
                TableRow cells=new TableRow(ui.a) {
                    protected void dispatchDraw(android.graphics.Canvas canvas) {
                        super.dispatchDraw(canvas);
                        if (getTop()>0) canvas.drawLine(0,0,getWidth(),0,rule);
                        for (int i=1;i<getChildCount();i++) {
                            int x=getChildAt(i).getLeft();
                            canvas.drawLine(x,0,x,getHeight(),rule);
                        }
                    }
                };
                for (Node cell=row.getFirstChild();cell!=null;cell=cell.getNext()) {
                    SpannableStringBuilder value=new SpannableStringBuilder();
                    visit(cell,value,links);
                    TextView v=paragraph(value);
                    v.setTextSize(Math.max(12,ui.font*.93f));
                    Views.lineHeight(v,1.55f);
                    ui.pad(v,11,9);
                    v.setMinWidth(ui.dp(76));
                    v.setMaxWidth(ui.dp(250));
                    if (part instanceof TableHead) v.setTypeface(Typeface.DEFAULT_BOLD);
                    cells.addView(v);
                }
                table.addView(cells);
            }
        }
        HorizontalScrollView scroll=new HorizontalScrollView(ui.a);
        scroll.setFillViewport(true);
        scroll.setBackground(ui.rounded(0xff242424,14));
        scroll.setForeground(ui.outlined(0,0xff444444,14));
        scroll.setClipToOutline(true);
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
        if (n instanceof Heading) b.setSpan(new RelativeSizeSpan(1.15f),start,b.length(),Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        if (n instanceof Emphasis) style=new StyleSpan(Typeface.ITALIC);
        if (n instanceof Strikethrough) style=new StrikethroughSpan();
        if (n instanceof Code) {
            style=new TypefaceSpan("monospace");
            b.setSpan(new BackgroundColorSpan(0xff313133),start,b.length(),Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            b.setSpan(new RelativeSizeSpan(.93f),start,b.length(),Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        if (n instanceof BlockQuote) style=new QuoteSpan(0xff666666);
        if (n instanceof ListItem) style=new LeadingMarginSpan.Standard(ui.dp(4),ui.dp(23));
        if (n instanceof org.commonmark.node.Link && links)
            link(b,start,((org.commonmark.node.Link)n).getDestination());
        if (style!=null) b.setSpan(style,start,b.length(),Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
    }
}
