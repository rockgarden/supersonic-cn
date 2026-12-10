import { Table } from 'antd';
import React from 'react';

type Props = {
  columnConfig?: any[];
  dataSource: any;
  loading?: boolean;
};

const TagTable: React.FC<Props> = ({ columnConfig, dataSource, loading = false }) => {
  return (
    <div style={{ height: '100%' }}>
      {/* {Array.isArray(columns) && columns.length > 0 && ( */}
      <Table
        columns={columnConfig}
        dataSource={dataSource}
        scroll={{ x: 200, y: 700 }}
        loading={loading}
        onChange={() => {}}
      />
      {/* )} */}
    </div>
  );
};

export default TagTable;
