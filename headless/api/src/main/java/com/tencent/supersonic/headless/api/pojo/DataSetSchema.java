package com.tencent.supersonic.headless.api.pojo;

import lombok.Data;
import org.apache.commons.lang3.StringUtils;

import java.io.Serializable;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

@Data
public class DataSetSchema implements Serializable {

    private String databaseType;
    private String databaseVersion;
    private SchemaElement dataSet;
    private Set<SchemaElement> metrics = new HashSet<>();
    private Set<SchemaElement> dimensions = new HashSet<>();
    private Set<SchemaElement> tags = new HashSet<>();
    private Set<SchemaElement> dimensionValues = new HashSet<>();
    private Set<SchemaElement> terms = new HashSet<>();
    private QueryConfig queryConfig;

    public Long getDataSetId() {
        return dataSet == null ? null : dataSet.getDataSetId();
    }

    public SchemaElement getElement(SchemaElementType elementType, long elementID) {
        Optional<SchemaElement> element = Optional.empty();

        switch (elementType) {
            case DATASET:
                element = Optional.of(dataSet);
                break;
            case METRIC:
                element = metrics.stream().filter(e -> e.getId() == elementID).findFirst();
                break;
            case DIMENSION:
                element = dimensions.stream().filter(e -> e.getId() == elementID).findFirst();
                break;
            case VALUE:
                element = dimensionValues.stream().filter(e -> e.getId() == elementID).findFirst();
                break;
            case TAG:
                element = tags.stream().filter(e -> e.getId() == elementID).findFirst();
                break;
            case TERM:
                element = terms.stream().filter(e -> e.getId() == elementID).findFirst();
                break;
            default:
        }

        return element.orElse(null);
    }

    public Map<String, String> getBizNameToName() {
        List<SchemaElement> allElements = new ArrayList<>();
        allElements.addAll(getDimensions());
        allElements.addAll(getMetrics());
        return allElements.stream()
                .filter(element -> element != null && element.getBizName() != null
                        && element.getName() != null)
                .collect(Collectors.toMap(SchemaElement::getBizName,
                SchemaElement::getName, (k1, k2) -> k1));
    }

    public TimeDefaultConfig getDetailTypeTimeDefaultConfig() {
        if (queryConfig == null) {
            return null;
        }
        if (queryConfig.getDetailTypeDefaultConfig() == null) {
            return null;
        }
        return queryConfig.getDetailTypeDefaultConfig().getTimeDefaultConfig();
    }

    public TimeDefaultConfig getMetricTypeTimeDefaultConfig() {
        if (queryConfig == null) {
            return null;
        }
        if (queryConfig.getAggregateTypeDefaultConfig() == null) {
            return null;
        }
        return queryConfig.getAggregateTypeDefaultConfig().getTimeDefaultConfig();
    }

    public boolean containsPartitionDimensions() {
        return dimensions.stream().anyMatch(this::isPartitionOrTimeDimension);
    }

    /**
     * Returns all partition/time dimensions in deterministic priority order:
     * 1) explicit partition_time dimensions;
     * 2) time dimensions with explicit DimensionTimeTypeParams (e.g. granularity);
     * 3) time dimensions belonging to models with more metrics (fact-table time over entity attributes);
     * 4) stable tie-break by id / name ascending (avoids random HashSet iteration order).
     */
    public List<SchemaElement> getTimeDimensions() {
        if (dimensions == null || dimensions.isEmpty()) {
            return new ArrayList<>();
        }
        Map<Long, Long> metricCountByModel = new HashMap<>();
        if (metrics != null) {
            for (SchemaElement metric : metrics) {
                if (metric != null && metric.getModel() != null) {
                    metricCountByModel.merge(metric.getModel(), 1L, Long::sum);
                }
            }
        }
        Comparator<SchemaElement> priorityComparator = Comparator
                .comparing((SchemaElement d) -> !d.isPartitionTime())
                .thenComparing(d -> !hasExplicitTimeParams(d))
                .thenComparing(d -> -metricCountByModel.getOrDefault(d.getModel(), 0L))
                .thenComparing(SchemaElement::getId, Comparator.nullsLast(Long::compareTo))
                .thenComparing(SchemaElement::getName, Comparator.nullsLast(String::compareTo));
        return dimensions.stream()
                .filter(this::isPartitionOrTimeDimension)
                .sorted(priorityComparator)
                .collect(Collectors.toList());
    }

    public SchemaElement getPartitionDimension() {
        List<SchemaElement> timeDimensions = getTimeDimensions();
        return timeDimensions.isEmpty() ? null : timeDimensions.get(0);
    }

    private boolean hasExplicitTimeParams(SchemaElement dimension) {
        if (dimension == null || dimension.getTypeParams() == null) {
            return false;
        }
        return StringUtils.isNotBlank(dimension.getTypeParams().getTimeGranularity())
                || StringUtils.isNotBlank(dimension.getTypeParams().getIsPrimary());
    }

    private boolean isPartitionOrTimeDimension(SchemaElement dimension) {
        if (dimension == null) {
            return false;
        }
        return dimension.isPartitionTime()
                || dimension.isTimeDimension()
                || StringUtils.isNotBlank(dimension.getTimeFormat());
    }

    public SchemaElement getPrimaryKey() {
        for (SchemaElement dimension : dimensions) {
            if (dimension.isPrimaryKey()) {
                return dimension;
            }
        }
        return null;
    }

    public String getPartitionTimeFormat() {
        List<SchemaElement> timeDimensions = getTimeDimensions();
        for (SchemaElement dimension : timeDimensions) {
            String partitionTimeFormat = dimension.getPartitionTimeFormat();
            if (StringUtils.isNotBlank(partitionTimeFormat)) {
                return partitionTimeFormat;
            }
        }
        for (SchemaElement dimension : timeDimensions) {
            String timeFormat = dimension.getTimeFormat();
            if (StringUtils.isNotBlank(timeFormat)) {
                return timeFormat;
            }
        }
        return null;
    }
}
