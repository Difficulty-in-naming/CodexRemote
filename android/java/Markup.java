package studio.minigames.codexremote;

import android.graphics.Typeface;
import android.text.*;
import android.text.method.LinkMovementMethod;
import android.text.style.*;
import android.view.View;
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
        TextView v=ui.text(body,ui.font,Views.WHITE);
        v.setLineSpacing(ui.dp(3),1.17f);
        v.setTextIsSelectable(true);
        v.setMovementMethod(LinkMovementMethod.getInstance());
        v.setLinkTextColor(Views.BLUE);
        return v;
    }

    void render(LinearLayout box,String source,boolean links) {
        box.removeAllViews();
        if (source.isEmpty()) return;
        Node doc=parser.parse(source);
        int number=0;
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
            if (block instanceof TableBlock) {
                TableLayout table=new TableLayout(ui.a);
                for (Node part=block.getFirstChild();part!=null;part=part.getNext()) {
                    for (Node row=part.getFirstChild();row!=null;row=row.getNext()) {
                        TableRow cells=new TableRow(ui.a);
                        for (Node cell=row.getFirstChild();cell!=null;cell=cell.getNext()) {
                            SpannableStringBuilder value=new SpannableStringBuilder();
                            visit(cell,value,links);
                            TextView v=paragraph(value);
                            ui.pad(v,10,8);
                            v.setMaxWidth(ui.dp(250));
                            if (part instanceof TableHead) v.setTypeface(Typeface.DEFAULT_BOLD);
                            cells.addView(v);
                        }
                        cells.setBackgroundColor((number++%2==0)?0xff28282a:0xff202022);
                        table.addView(cells);
                    }
                }
                HorizontalScrollView scroll=new HorizontalScrollView(ui.a);
                scroll.addView(table);
                ui.put(box,scroll,6);
            } else {
                SpannableStringBuilder body=new SpannableStringBuilder();
                visit(block,body,links);
                if (body.length()==0) continue;
                TextView v=paragraph(body);
                if (block instanceof FencedCodeBlock || block instanceof IndentedCodeBlock) {
                    v.setBackground(ui.rounded(0xff242426,10));
                    ui.pad(v,12,10);
                    v.setTypeface(Typeface.MONOSPACE);
                }
                ui.put(box,v,5);
            }
        }
    }

    private void visit(Node n,SpannableStringBuilder b,boolean links) {
        int start=b.length();
        if (n instanceof Text) b.append(((Text)n).getLiteral());
        else if (n instanceof SoftLineBreak || n instanceof HardLineBreak) b.append('\n');
        else if (n instanceof Code) b.append(((Code)n).getLiteral());
        else if (n instanceof FencedCodeBlock) b.append(((FencedCodeBlock)n).getLiteral());
        else if (n instanceof IndentedCodeBlock) b.append(((IndentedCodeBlock)n).getLiteral());
        else if (n instanceof ThematicBreak) b.append("────────");
        else if (n instanceof BlockQuote) b.append("▏ ");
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
        if (n instanceof Code) style=new TypefaceSpan("monospace");
        if (n instanceof org.commonmark.node.Link && links) {
            String key=((org.commonmark.node.Link)n).getDestination();
            if (key.matches("#doc-\\d{1,18}-\\d{1,9}")) style=new ClickableSpan(){
                public void onClick(View v) { ui.document(key); }
            };
        }
        if (style!=null) b.setSpan(style,start,b.length(),Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
    }
}
