package com.ledger.utils;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import com.ledger.service.excep.common.ServerException;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

public class JsonOperator {
    public static JSONArray getMapFromJson(String name) {
        String resource = "/json/" + name + ".json";
        try (InputStream input = JsonOperator.class.getResourceAsStream(resource)) {
            if (input == null) {
                throw new ServerException("读取JSON文件失败");
            }
            JSONObject json = JSON.parseObject(new String(input.readAllBytes(), StandardCharsets.UTF_8));
            return json == null ? null : json.getJSONArray(name);
        } catch (IOException error) {
            throw new ServerException("读取JSON文件失败");
        }
    }
}
