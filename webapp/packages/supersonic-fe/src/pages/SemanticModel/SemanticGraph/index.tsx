import React, { useEffect, useState, useRef } from 'react';
import { useModel } from '@umijs/max';
import {
  typeConfigs,
  formatterRelationData,
  loopNodeFindDataSource,
  getNodeConfigByType,
} from './utils';
import { message } from 'antd';
import {
  getDomainSchemaRela,
  getModelRelaList,
  getViewInfoList,
  createOrUpdateViewInfo,
} from '../service';
import { jsonParse } from '@/utils/utils';
import { Item, TreeGraphData, NodeConfig, IItemBaseConfig } from '@antv/g6-core';
import initTooltips from './components/ToolTips';
import initContextMenu from './components/ContextMenu';
// import initLegend from './components/Legend';
import { SemanticNodeType } from '../enum';
import G6 from '@antv/g6';
import { ISemantic, IDataSource } from '../data';

import NodeInfoDrawer from './components/NodeInfoDrawer';
import DimensionInfoModal from '../components/DimensionInfoModal';
import MetricInfoCreateForm from '../components/MetricInfoCreateForm';
import DeleteConfirmModal from './components/DeleteConfirmModal';
import ClassModelTypeModal from '../components/ClassModelTypeModal';
import GraphToolBar from './components/GraphToolBar';
import ModelRelationFormDrawer from './components/ModelRelationFormDrawer';
import ControlToolBar from './components/ControlToolBar';

import {
  GraphLayoutType,
  GraphLayoutMap,
  updateGraphDataCollapsed,
  lessNodeZoomRealAndMoveCenter,
} from './utils';

type Props = Record<string, never>;

const SemanticGraph: React.FC<Props> = ({}) => {
  const ref = useRef(null);
  const dataSourceRef = useRef<ISemantic.IDomainSchemaRelaList>([]);
  const [graphData, setGraphData] = useState<TreeGraphData>();
  const [createDimensionModalVisible, setCreateDimensionModalVisible] = useState<boolean>(false);
  const [createMetricModalVisible, setCreateMetricModalVisible] = useState<boolean>(false);
  const [infoDrawerVisible, setInfoDrawerVisible] = useState<boolean>(false);

  const [currentNodeData, setCurrentNodeData] = useState<any>();

  const legendDataRef = useRef<any[]>([]);
  const graphRef = useRef<any>(null);

  const [dimensionItem, setDimensionItem] = useState<ISemantic.IDimensionItem>();

  const [metricItem, setMetricItem] = useState<ISemantic.IMetricItem>();

  const [nodeDataSource, setNodeDataSource] = useState<any>();

  const [dataSourceInfoList, setDataSourceInfoList] = useState<IDataSource.IDataSourceItem[]>([]);

  const domainModel = useModel('SemanticModel.domainData');
  const modelModel = useModel('SemanticModel.modelData');
  const dimensionModel = useModel('SemanticModel.dimensionData');
  const metricModel = useModel('SemanticModel.metricData');

  const { selectDomainId, selectDomainName } = domainModel;
  const { selectModelId: modelId } = modelModel;
  const { MdimensionList: dimensionList, MrefreshDimensionList } = dimensionModel;
  const { MmetricList: metricList, MrefreshMetricList } = metricModel;

  const dimensionListRef = useRef<ISemantic.IDimensionItem[]>([]);
  const metricListRef = useRef<ISemantic.IMetricItem[]>([]);

  const [confirmModalOpenState, setConfirmModalOpenState] = useState<boolean>(false);
  const [createDataSourceModalOpen, setCreateDataSourceModalOpen] = useState(false);

  const graphShowTypeRef = useRef<SemanticNodeType>();
  const [graphShowTypeState, setGraphShowTypeState] = useState<SemanticNodeType>();

  const [modelRelationDrawerOpen, setModelRelationDrawerOpen] = useState<boolean>(false);
  const [nodeModel, setNodeModel] = useState<{
    sourceData: ISemantic.IModelItem;
    targetData: ISemantic.IModelItem;
  }>({ sourceData: {} as ISemantic.IModelItem, targetData: {} as ISemantic.IModelItem });

  // const [relationData, setRelationData] = useState<any[]>([]);
  const relationDataListRef = useRef<any>([]);

  const [relationConfig, setRelationConfig] = useState<any>({});

  const [currentRelationDataItem, setCurrentRelationDataItem] = useState<any>({});

  const [currentEdgeItem, setCurrentEdgeItem] = useState<any>();

  const graphLegendDataSourceIds = useRef<string[]>();

  useEffect(() => {
    dimensionListRef.current = dimensionList;
    metricListRef.current = metricList;
  }, [dimensionList, metricList]);

  const handleSeachNode = (text: string) => {
    const filterData = dataSourceRef.current.reduce(
      (data: ISemantic.IDomainSchemaRelaList, item: ISemantic.IDomainSchemaRelaItem) => {
        const { dimensions, metrics } = item;
        const dimensionsList =
          dimensions?.filter((dimension) => {
            return dimension.name.includes(text);
          }) || [];
        const metricsList =
          metrics?.filter((metric) => {
            return metric.name.includes(text);
          }) || [];
        data.push({
          ...item,
          dimensions: dimensionsList,
          metrics: metricsList,
        });
        return data;
      },
      [],
    );
    const rootGraphData = changeGraphData(filterData);
    refreshGraphData(rootGraphData);
  };

  const changeGraphData = (dataSourceList: ISemantic.IDomainSchemaRelaList): TreeGraphData => {
    const relationData = formatterRelationData({
      dataSourceList,
      type: graphShowTypeRef.current,
      limit: 20,
      showDataSourceId: graphLegendDataSourceIds.current,
    });

    const graphRootData = {
      id: 'root',
      name: selectDomainName,
      children: relationData,
    };
    return graphRootData;
  };

  const initLegendData = (graphRootData: TreeGraphData) => {
    const legendList = graphRootData?.children?.map((item: any) => {
      const { id, name } = item;
      return {
        id,
        label: name,
        order: 4,
        ...typeConfigs.datasource,
      };
    });
    legendDataRef.current = legendList as any;
  };

  const queryDataSourceList = async (params: {
    domainId: number;
    graphShowType?: SemanticNodeType;
  }) => {
    const { code, data } = await getDomainSchemaRela(params.domainId);
    if (code === 200) {
      if (data) {
        setDataSourceInfoList(
          data.map((item: ISemantic.IDomainSchemaRelaItem) => {
            return item.model;
          }),
        );
        const graphRootData = changeGraphData(data);
        dataSourceRef.current = data;
        initLegendData(graphRootData);
        setGraphData(graphRootData);
        return graphRootData;
      }
      return false;
    } else {
      return false;
    }
  };

  const drawerEdgeFromConfig = (relationConfigData: any) => {
    const { config } = relationConfigData;
    const parseConfig = jsonParse(config, []);
    if (Array.isArray(parseConfig)) {
      parseConfig.forEach((item) => {
        graphRef?.current?.addItem('edge', item);
      });
    }
  };

  const getRelationConfig = async (domainId: number) => {
    const { code, data, msg } = await getViewInfoList(domainId);
    if (code === 200) {
      const target = data[0];
      if (target) {
        setRelationConfig(target);
        drawerEdgeFromConfig(target);
      }
    } else {
      message.error(msg);
    }
  };

  const saveRelationConfig = async (domainId: number, graphData: any) => {
    const configData = {
      id: relationConfig?.id,
      domainId: domainId,
      type: 'modelEdgeRelation',
      config: JSON.stringify(graphData),
    };
    const { code, msg } = await createOrUpdateViewInfo(configData);
    if (code === 200) {
      setRelationConfig(configData);
      queryModelRelaList(selectDomainId!);
    } else {
      message.error(msg);
    }
  };

  const queryModelRelaList = async (domainId: number) => {
    const { code, data, msg } = await getModelRelaList(domainId);
    if (code === 200) {
      // setRelationData(data);
      relationDataListRef.current = data;
    } else {
      message.error(msg);
    }
  };

  const handleDeleteEdge = () => {
    graphRef.current.removeItem(currentEdgeItem);
    setCurrentEdgeItem(undefined);
    saveModelRelationEdges();
  };

  useEffect(() => {
    graphLegendDataSourceIds.current = undefined;
    graphRef.current = null;
    queryDataSourceList({ domainId: selectDomainId! });
    queryModelRelaList(selectDomainId!);
    // deleteRelationConfig(16);
  }, [selectDomainId]);

  // const getLegendDataFilterFunctions = () => {
  //   legendDataRef.current.map((item: any) => {
  //     const { id } = item;
  //     legendDataFilterFunctions.current = {
  //       ...legendDataFilterFunctions.current,
  //       [id]: (d: any) => {
  //         if (d.legendType === id) {
  //           return true;
  //         }
  //         return false;
  //       },
  //     };
  //   });
  // };

  // const setAllActiveLegend = (legend: any) => {
  //   const legendCanvas = legend._cfgs.legendCanvas;
  //   if (!legendCanvas) {
  //     return;
  //   }
  //   // 从图例中找出node-group节点;
  //   const group = legendCanvas.find((e: any) => e.get('name') === 'node-group');
  //   // 数据源的图例节点在node-group中的children中；
  //   const groups = group.get('children');
  //   groups.forEach((itemGroup: any) => {
  //     const labelText = itemGroup.find((e: any) => e.get('name') === 'circle-node-text');
  //     // legend中activateLegend事件触发在图例节点的Text上，方法中存在向上溯源的逻辑：const shapeGroup = shape.get('parent');
  //     // 因此复用实例方法时，在这里不能直接将图例节点传入，需要在节点的children中找任意一个元素作为入参；
  //     legend.activateLegend(labelText);
  //   });
  // };

  const handleContextMenuClickEdit = (item: IItemBaseConfig) => {
    const targetData = item.model as any;
    if (!targetData) {
      return;
    }
    const datasource = loopNodeFindDataSource(item);
    if (datasource) {
      setNodeDataSource({
        ...datasource,
        id: datasource.uid,
      });
    }
    if (targetData.nodeType === SemanticNodeType.DATASOURCE) {
      setCreateDataSourceModalOpen(true);
      return;
    }
    if (targetData.nodeType === SemanticNodeType.DIMENSION) {
      /*
       * 2026-10-22
       * 原来的代码需要从维度列表中找出对应的维度项，设置到维度弹窗中，但是并没有加载维度列表的动作
       * 实际节点中的数据已经包含了维度项的所有信息，所以直接使用节点中的数据即可设置到弹窗中
       */
      setDimensionItem({ ...targetData, id: targetData.uid });
      setCreateDimensionModalVisible(true);
      return;
    }
    if (targetData.nodeType === SemanticNodeType.METRIC) {
      /* 2026-10-22 同上 */
      setMetricItem({ ...targetData, id: targetData.uid });
      setCreateMetricModalVisible(true);
      return;
    }
  };

  const handleContextMenuClickCreate = (item: IItemBaseConfig, key: string) => {
    const datasource = item.model;
    if (!datasource) {
      return;
    }
    setNodeDataSource({
      ...datasource,
      id: datasource.uid,
    });
    if (key === 'createDimension') {
      setCreateDimensionModalVisible(true);
    }
    if (key === 'createMetric') {
      setCreateMetricModalVisible(true);
    }
    setDimensionItem(undefined);
    setMetricItem(undefined);
  };

  const handleContextMenuClickDelete = (item: IItemBaseConfig) => {
    const targetData = item.model;
    if (!targetData) {
      return;
    }
    if (targetData.nodeType === SemanticNodeType.DATASOURCE) {
      setCurrentNodeData({
        ...targetData,
        id: targetData.uid,
      });
      setConfirmModalOpenState(true);
      return;
    }
    if (targetData.nodeType === SemanticNodeType.DIMENSION) {
      /* 2026-10-22 同上 */
      setCurrentNodeData({ ...targetData, id: targetData.uid });
      setConfirmModalOpenState(true);
    }
    if (targetData.nodeType === SemanticNodeType.METRIC) {
      /* 2026-10-22 同上 */
      setCurrentNodeData({ ...targetData, id: targetData.uid });
      setConfirmModalOpenState(true);
    }
  };

  const handleContextMenuClick = (key: string, item: Item) => {
    if (!item?._cfg) {
      return;
    }
    switch (key) {
      case 'edit':
      case 'editDatasource':
        handleContextMenuClickEdit(item._cfg);
        break;
      case 'delete':
      case 'deleteDatasource':
        handleContextMenuClickDelete(item._cfg);
        break;
      case 'createDimension':
      case 'createMetric':
        handleContextMenuClickCreate(item._cfg, key);
        break;
      default:
        break;
    }
  };

  const modelRelationDataInit = (fromModelId: number, toModelId: number) => {
    const targetData = relationDataListRef.current.find((item: any) => {
      return item.fromModelId === fromModelId && item.toModelId === toModelId;
    });
    setCurrentRelationDataItem(targetData);
  };

  const handleNodeTypeClick = (nodeData: any) => {
    setCurrentNodeData(nodeData);
    setInfoDrawerVisible(true);
  };

  useEffect(() => {
    if (!Array.isArray(graphData?.children)) {
      return;
    }
    const container = document.getElementById('semanticGraph');
    const width = container!.scrollWidth;
    const height = container!.scrollHeight || 500;

    const graph = graphRef.current;

    if (!graph && graphData) {
      // const graphNodeList = flatGraphDataNode(graphData.children);
      const graphConfigKey = GraphLayoutType.Mindmap;
      // graphNodeList.length > 20 ? GraphLayoutType.Dendrogram : GraphLayoutType.Mindmap;
      // const graphConfigKey = 'mindmap';
      // const graphConfigKey = 'dendrogram';
      // getLegendDataFilterFunctions();
      // const toolbar = initToolBar({ onSearch: handleSeachNode, onClick: handleToolBarClick });
      const tooltip = initTooltips();
      const contextMenu = initContextMenu({
        onMenuClick: handleContextMenuClick,
      });

      G6.registerNode(
        'rect-node',
        {
          afterDraw(cfg: any, group: any) {
            // 只有有子节点时才显示展开/收起图标
            if (cfg!.children?.length) {
              group!.addShape('marker', {
                attrs: {
                  x: -45,
                  y: 0,
                  r: 6,
                  symbol: cfg!.collapsed ? G6.Marker.expand : G6.Marker.collapse,
                  fill: '#fff',
                  stroke: '#999',
                  lineWidth: 1,
                  cursor: 'pointer',
                },
                name: 'collapse-icon',
              });
            }
          },
        },
        'rect',
      );

      let sourceAnchorIdx: any;
      let targetAnchorIdx: any;

      graphRef.current = new G6.TreeGraph({
        container: 'semanticGraph',
        width,
        height,
        modes: {
          default: [
            {
              type: 'collapse-expand',
              onChange: function onChange(item, collapsed) {
                const data = item!.get('model');
                data.collapsed = collapsed;

                const group = item!.getContainer();
                const icon = group.find((e) => e.get('name') === 'collapse-icon');

                if (icon) {
                  icon.attr('symbol', data.collapsed ? G6.Marker.expand : G6.Marker.collapse);
                }
                return true;
              },
            },
            // config the shouldBegin for drag-node to avoid node moving while dragging on the anchor-point circles
            {
              type: 'drag-node',
              shouldBegin: (e) => {
                if (e.target.get('name') === 'anchor-point') return false;
                return true;
              },
            },
            'scroll-canvas',
            'drag-canvas',
            // config the shouldBegin and shouldEnd to make sure the create-edge is began and ended at anchor-point circles
            {
              type: 'create-edge',
              trigger: 'drag', // set the trigger to be drag to make the create-edge triggered by drag
              shouldBegin: (e) => {
                // avoid beginning at other shapes on the node
                if (e.target && e.target.get('name') !== 'anchor-point') return false;
                sourceAnchorIdx = e.target.get('anchorPointIdx');
                e.target.set('links', e.target.get('links') + 1); // cache the number of edge connected to this anchor-point circle
                return true;
              },
              shouldEnd: (e) => {
                // avoid ending at other shapes on the node
                if (e.target && e.target.get('name') !== 'anchor-point') return false;
                if (e.target) {
                  targetAnchorIdx = e.target.get('anchorPointIdx');
                  e.target.set('links', e.target.get('links') + 1); // cache the number of edge connected to this anchor-point circle
                  return true;
                }
                targetAnchorIdx = undefined;
                return true;
              },
            },
            // {
            //   type: 'zoom-canvas',
            //   sensitivity: 0.3, // 设置缩放灵敏度，值越小，缩放越不敏感，默认值为 1
            // },
            {
              type: 'activate-relations',
              trigger: 'mouseenter', // 触发方式，可以是 'mouseenter' 或 'click'
              resetSelected: true, // 点击空白处时，是否取消高亮
            },
          ],
        },
        plugins: [tooltip, contextMenu],
        defaultNode: {
          type: 'rect-node',
          style: {
            fill: '#eee',
            stroke: '#ccc',
          },
        },
        defaultEdge: {
          ...GraphLayoutMap[graphConfigKey].defaultEdge,
        },
        layout: {
          ...GraphLayoutMap[graphConfigKey].layout,
        },
      });

      // 预处理：所有子节点默认折叠
      updateGraphDataCollapsed(graphData, true);

      graphRef.current.set('initGraphData', graphData);
      graphRef.current.set('initDataSource', dataSourceRef.current);

      // const legendCanvas = legend._cfgs.legendCanvas;

      // legend模式事件方法bindEvents会有点击图例空白清空选中的逻辑，在注册click事件前，先将click事件队列清空；
      // legend._cfgs.legendCanvas._events.click = [];
      // legendCanvas.on('click', () => {
      //   // @ts-ignore findLegendItemsByState为Legend的 private方法，忽略ts校验
      //   const activedNodeList = legend.findLegendItemsByState('active');
      //   // 获取当前所有激活节点后进行数据遍历筛选；
      //   const activedNodeIds = activedNodeList.map((item: IGroup) => {
      //     return item.cfg.id;
      //   });
      //   const graphDataClone = cloneDeep(graphData);
      //   const filterGraphDataChildren = Array.isArray(graphDataClone?.children)
      //     ? graphDataClone.children.reduce((children: TreeGraphData[], item: TreeGraphData) => {
      //         if (activedNodeIds.includes(item.id)) {
      //           children.push(item);
      //         }
      //         return children;
      //       }, [])
      //     : [];
      //   graphDataClone.children = filterGraphDataChildren;
      //   refreshGraphData(graphDataClone);
      // });

      graphRef.current.node(function (node: NodeConfig) {
        return getNodeConfigByType(node, {
          label: node.name,
        });
      });

      graphRef.current.on('aftercreateedge', (e: any) => {
        // update the sourceAnchor and targetAnchor for the newly added edge
        const model = e?.item?.getModel?.() || {};
        const { targetAnchor, sourceAnchor } = model;
        if (!targetAnchor && !sourceAnchor) {
          graphRef.current.updateItem(e.edge, {
            sourceAnchor: sourceAnchorIdx,
            targetAnchor: targetAnchorIdx,
            label: '模型关系编辑',
            style: {
              stroke: '#296df3',
              endArrow: true,
            },
          });
          const sourceNode = e.edge.get('sourceNode');
          const targetnode = e.edge.get('targetNode');
          graphRef.current.setItemState(sourceNode, 'showAnchors', false);
          graphRef.current.setItemState(targetnode, 'showAnchors', false);
        }

        // update the curveOffset for parallel edges
        // const edges = graphRef.current.save().edges;

        // const savedGraph = graphRef.current.save();
        // const edges = [];

        // // savedGraph.children.forEach((root) => {
        // traverse(savedGraph, null);
        // // });

        // function traverse(node, parent) {
        //   if (Array.isArray(node.children)) {
        //     node.children.forEach((child) => {
        //       if (child.type === 'edge') {
        //         // 假设边的节点类型为 'edge'
        //         edges.push({
        //           source: parent ? parent.id : null,
        //           target: child.id,
        //           // 其他边的属性
        //         });
        //       }
        //       traverse(child, node);
        //     });
        //   }
        // }

        // // processParallelEdgesOnAnchorPoint(edges);
        // graphRef.current.getEdges().forEach((edge, i) => {
        //   graphRef.current.updateItem(edge, {
        //     curveOffset: edges[i].curveOffset,
        //     curvePosition: edges[i].curvePosition,
        //   });
        // });
      });

      graphRef.current.on('afteradditem', (e: any) => {
        const model = e!.item!.getModel();
        const { sourceAnchor, targetAnchor } = model;
        if (e.item && e.item.getType() === 'edge') {
          if (!sourceAnchor) {
            graphRef.current.updateItem(e.item, {
              sourceAnchor: sourceAnchorIdx,
            });
          }
          if (sourceAnchor && targetAnchor) {
            graphRef.current.updateItem(e.item, {
              label: '模型关系编辑',
              style: {
                stroke: '#296df3',
                endArrow: true,
              },
            });
          }
        }
      });

      graphRef.current.on('afterremoveitem', (e: any) => {
        if (e.item && e.item.source && e.item.target) {
          const sourceNode = graphRef.current.findById(e.item.source);
          const targetNode = graphRef.current.findById(e.item.target);
          const { sourceAnchor, targetAnchor } = e.item;
          if (sourceNode && !isNaN(sourceAnchor)) {
            const sourceAnchorShape = sourceNode
              .getContainer()
              .find(
                (ele: any) =>
                  ele.get('name') === 'anchor-point' && ele.get('anchorPointIdx') === sourceAnchor,
              );
            sourceAnchorShape.set('links', sourceAnchorShape.get('links') - 1);
          }
          if (targetNode && !isNaN(targetAnchor)) {
            const targetAnchorShape = targetNode
              .getContainer()
              .find(
                (ele: any) =>
                  ele.get('name') === 'anchor-point' && ele.get('anchorPointIdx') === targetAnchor,
              );
            targetAnchorShape.set('links', targetAnchorShape.get('links') - 1);
          }
        }
      });

      graphRef.current.on('node:mouseenter', (e: any) => {
        graphRef.current.setItemState(e.item, 'showAnchors', true);
      });
      graphRef.current.on('node:mouseleave', (e: any) => {
        graphRef.current.setItemState(e.item, 'showAnchors', false);
      });
      graphRef.current.on('node:dragenter', (e: any) => {
        graphRef.current.setItemState(e.item, 'showAnchors', true);
      });
      graphRef.current.on('node:dragleave', (e: any) => {
        graphRef.current.setItemState(e.item, 'showAnchors', false);
      });
      graphRef.current.on('node:dragstart', (e: any) => {
        graphRef.current.setItemState(e.item, 'showAnchors', true);
      });
      graphRef.current.on('node:dragout', (e: any) => {
        graphRef.current.setItemState(e.item, 'showAnchors', false);
      });

      graphRef.current.data(graphData);
      graphRef.current.render();

      // const nodeCount = graphRef.current.getNodes().length;
      // if (nodeCount < 10) {
      lessNodeZoomRealAndMoveCenter(graphRef.current);
      // } else {
      // graphRef.current.fitView([80, 80]);
      // }

      graphRef.current.on('node:click', (evt: any) => {
        const item = evt.item; // 被操作的节点 item
        const itemData = item?._cfg?.model;
        if (itemData) {
          const { nodeType } = itemData;
          if (
            [
              SemanticNodeType.DIMENSION,
              SemanticNodeType.METRIC,
              SemanticNodeType.DATASOURCE,
            ].includes(nodeType)
          ) {
            handleNodeTypeClick(itemData);
            return;
          }
        }
      });

      graphRef.current.on('edge:click', (e: any) => {
        const model = e!.item!.getModel();
        const eleType = e!.item!.getType();
        const sourceNode = e.item.get('sourceNode');
        const targetNode = e.item.get('targetNode');
        if (eleType === 'node' || (eleType === 'edge' && model.sourceAnchor)) {
          if (sourceNode && targetNode) {
            const sourceData = sourceNode.getModel();
            const targetData = targetNode.getModel();
            setNodeModel({
              sourceData,
              targetData,
            });
            modelRelationDataInit(sourceData.uid, targetData.uid);
          }
          setCurrentEdgeItem(e.item);
          setModelRelationDrawerOpen(true);
        }
      });

      graphRef.current.on('canvas:click', () => {
        setInfoDrawerVisible(false);
        setModelRelationDrawerOpen(false);
      });

      // const rootNode = graphRef.current.findById('root');
      // graphRef.current.hideItem(rootNode);
      getRelationConfig(selectDomainId!);
      if (typeof window !== 'undefined')
        window.onresize = () => {
          if (!graphRef.current || graphRef.current.get('destroyed')) return;
          if (!container || !container.scrollWidth || !container.scrollHeight) return;
          graphRef.current.changeSize(container.scrollWidth, container.scrollHeight);
        };
    }
  }, [graphData]);

  const updateGraphData = async (params?: { graphShowType?: SemanticNodeType }) => {
    const graphRootData = await queryDataSourceList({
      domainId: selectDomainId!,
      graphShowType: params?.graphShowType,
    });
    if (graphRootData) {
      // 预处理：所有子节点默认折叠
      updateGraphDataCollapsed(graphRootData, true);
      refreshGraphData(graphRootData);
    }
  };

  const refreshGraphData = (graphRootData: TreeGraphData) => {
    graphRef.current.changeData(graphRootData);
    // const rootNode = graphRef.current.findById('root');
    // graphRef.current.hideItem(rootNode);
    // graphRef.current.fitView();
    drawerEdgeFromConfig(relationConfig);
    lessNodeZoomRealAndMoveCenter(graphRef.current);
  };

  const saveModelRelationEdges = () => {
    const edges = graphRef.current.getEdges();
    const edgesModel = edges.map((edge: any) => edge.getModel());
    const modelRelationEdges = edgesModel.filter(
      (edgeModel: any) => edgeModel.sourceAnchor && edgeModel.targetAnchor,
    );
    saveRelationConfig(selectDomainId!, modelRelationEdges);
  };

  return (
    <>
      {/* <GraphLegend
        legendOptions={legendDataRef.current}
        defaultCheckAll={true}
        onChange={(nodeIds: string[]) => {
          graphLegendDataSourceIds.current = nodeIds;
          const rootGraphData = changeGraphData(dataSourceRef.current);
          refreshGraphData(rootGraphData);
        }}
      />
      {visibleModeOpen && (
        <GraphLegendVisibleModeItem
          value={graphShowTypeState}
          onChange={(showType) => {
            graphShowTypeRef.current = showType;
            setGraphShowTypeState(showType);
            const rootGraphData = changeGraphData(dataSourceRef.current);
            refreshGraphData(rootGraphData);
          }}
        />
      )} */}

      <ControlToolBar
        graph={graphRef.current}
        updateGraphDataCollapsed={updateGraphDataCollapsed}
        onSearch={(text) => {
          handleSeachNode(text);
        }}
        onShowTypeChange={(showType) => {
          graphShowTypeRef.current = showType;
          setGraphShowTypeState(showType);
          const rootGraphData = changeGraphData(dataSourceRef.current);
          refreshGraphData(rootGraphData);
        }}
        onAutoZoom={() => {
          const rootGraphData = changeGraphData(dataSourceRef.current);
          refreshGraphData(rootGraphData);
        }}
        // onZoomIn={() => {}}
        // onZoomOut={() => {}}
      />

      <GraphToolBar
        onClick={(params?: { eventName?: string }) => {
          const eventName = params?.eventName;
          setNodeDataSource(undefined);
          if (eventName === 'createDatabase') {
            setCreateDataSourceModalOpen(true);
          }
          if (eventName === 'createDimension') {
            setCreateDimensionModalVisible(true);
            setDimensionItem(undefined);
          }
          if (eventName === 'createMetric') {
            setCreateMetricModalVisible(true);
            setMetricItem(undefined);
          }
        }}
      />
      <div
        ref={ref}
        key={`${modelId}`}
        id="semanticGraph"
        style={{ width: '100%', height: 'calc(100vh - 175px)', position: 'relative' }}
      />
      <NodeInfoDrawer
        nodeData={currentNodeData}
        placement="right"
        onClose={() => {
          setInfoDrawerVisible(false);
        }}
        open={infoDrawerVisible}
        mask={false}
        getContainer={false}
        onEditBtnClick={(nodeData: any) => {
          handleContextMenuClickEdit({ model: nodeData });
          setInfoDrawerVisible(false);
        }}
        onNodeChange={(params?: { eventName?: string }) => {
          const eventName = params?.eventName;
          updateGraphData();
          setInfoDrawerVisible(false);
          if (eventName === SemanticNodeType.METRIC) {
            MrefreshMetricList({ modelId });
          }
          if (eventName === SemanticNodeType.DIMENSION) {
            MrefreshDimensionList({ modelId });
          }
        }}
      />

      {createDimensionModalVisible && (
        <DimensionInfoModal
          modelId={modelId!}
          domainId={selectDomainId!}
          bindModalVisible={createDimensionModalVisible}
          dimensionItem={dimensionItem}
          dataSourceList={nodeDataSource ? [nodeDataSource] : dataSourceInfoList}
          onSubmit={() => {
            setCreateDimensionModalVisible(false);
            updateGraphData();
            MrefreshDimensionList({ modelId });
          }}
          onCancel={() => {
            setCreateDimensionModalVisible(false);
          }}
        />
      )}
      {createMetricModalVisible && (
        <MetricInfoCreateForm
          domainId={selectDomainId!}
          modelId={modelId!}
          key={metricItem?.id}
          datasourceId={nodeDataSource?.id}
          createModalVisible={createMetricModalVisible}
          metricItem={metricItem}
          onSubmit={() => {
            setCreateMetricModalVisible(false);
            updateGraphData();
            MrefreshMetricList({ modelId });
          }}
          onCancel={() => {
            setCreateMetricModalVisible(false);
          }}
        />
      )}

      {createDataSourceModalOpen && (
        <ClassModelTypeModal
          open={createDataSourceModalOpen}
          modelItem={nodeDataSource}
          onSubmit={() => {
            updateGraphData();
          }}
          onCancel={() => {
            setNodeDataSource(undefined);
            setCreateDataSourceModalOpen(false);
          }}
        />
      )}
      {
        <DeleteConfirmModal
          open={confirmModalOpenState}
          onOkClick={() => {
            setConfirmModalOpenState(false);
            updateGraphData();
            if (graphShowTypeState === SemanticNodeType.DIMENSION) {
              MrefreshDimensionList({ modelId });
            } else {
              MrefreshMetricList({ modelId });
            }
          }}
          onCancelClick={() => {
            setConfirmModalOpenState(false);
          }}
          nodeData={currentNodeData}
        />
      }
      <ModelRelationFormDrawer
        domainId={selectDomainId!}
        nodeModel={nodeModel}
        relationData={currentRelationDataItem}
        onClose={() => {
          setCurrentRelationDataItem({});
          setModelRelationDrawerOpen(false);
        }}
        onSave={() => {
          saveModelRelationEdges();
          setCurrentRelationDataItem({});
          setModelRelationDrawerOpen(false);
        }}
        onDelete={() => {
          handleDeleteEdge();
          setCurrentRelationDataItem({});
          setModelRelationDrawerOpen(false);
        }}
        open={modelRelationDrawerOpen}
      />
    </>
  );
};
export default SemanticGraph;
