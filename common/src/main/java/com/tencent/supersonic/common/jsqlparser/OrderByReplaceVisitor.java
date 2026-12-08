package com.tencent.supersonic.common.jsqlparser;

import net.sf.jsqlparser.expression.Expression;
import net.sf.jsqlparser.expression.Function;
import net.sf.jsqlparser.schema.Column;
import net.sf.jsqlparser.statement.select.OrderByElement;
import net.sf.jsqlparser.statement.select.OrderByVisitorAdapter;

import java.util.Map;

public class OrderByReplaceVisitor extends OrderByVisitorAdapter {

    private final boolean exactReplace;
    private final Map<String, String> fieldNameMap;
    private final Map<String, String> functionFieldNameMap;

    public OrderByReplaceVisitor(Map<String, String> fieldNameMap, boolean exactReplace) {
        this(fieldNameMap, fieldNameMap, exactReplace);
    }

    public OrderByReplaceVisitor(Map<String, String> fieldNameMap,
            Map<String, String> functionFieldNameMap, boolean exactReplace) {
        this.fieldNameMap = fieldNameMap;
        this.functionFieldNameMap = functionFieldNameMap != null
                ? functionFieldNameMap : fieldNameMap;
        this.exactReplace = exactReplace;
    }

    @Override
    public void visit(OrderByElement orderBy) {
        Expression expression = orderBy.getExpression();
        if (expression instanceof Column) {
            SqlReplaceHelper.replaceColumn((Column) expression, fieldNameMap, exactReplace);
        } else if (expression instanceof Function) {
            SqlReplaceHelper.replaceFunction((Function) expression, functionFieldNameMap,
                    exactReplace);
        } else if (expression != null) {
            expression.accept(new FieldReplaceVisitor(fieldNameMap, functionFieldNameMap,
                    exactReplace));
        }
        super.visit(orderBy);
    }

}
