/** The preset components as json-render renderers, shared by the chat/Panel and Feed registries. */
import React, {type ReactNode} from 'react';
import type {FlightData, HotelListData, ListData, OrderItemData, SmartHomeData, WeatherData} from '../../model/presets';
import {FlightPreset} from './FlightPreset';
import {HotelListPreset} from './HotelListPreset';
import {ListPreset} from './ListPreset';
import {OrderItemPreset} from './OrderItemPreset';
import {SmartHomePreset} from './SmartHomePreset';
import {WeatherPreset} from './WeatherPreset';

type Context<P> = {props: P; children?: ReactNode; bindings?: Record<string, string>};
type Plain<D> = Context<{text?: string; data: D}>;
type Choosable<D> = Context<{text?: string; data: D; selection?: string[] | null}>;

export const presetRenderers = {
  FlightPreset: ({props, children}: Plain<FlightData>) => <FlightPreset text={props.text} data={props.data}>{children}</FlightPreset>,
  HotelListPreset: ({props, children, bindings}: Choosable<HotelListData>) =>
    <HotelListPreset text={props.text} data={props.data} selection={props.selection} binding={bindings?.selection}>{children}</HotelListPreset>,
  WeatherPreset: ({props, children}: Plain<WeatherData>) => <WeatherPreset text={props.text} data={props.data}>{children}</WeatherPreset>,
  OrderItemPreset: ({props, children, bindings}: Choosable<OrderItemData>) =>
    <OrderItemPreset text={props.text} data={props.data} selection={props.selection} binding={bindings?.selection}>{children}</OrderItemPreset>,
  SmartHomePreset: ({props, children}: Plain<SmartHomeData>) => <SmartHomePreset text={props.text} data={props.data}>{children}</SmartHomePreset>,
  ListPreset: ({props, children, bindings}: Choosable<ListData>) =>
    <ListPreset text={props.text} data={props.data} selection={props.selection} binding={bindings?.selection}>{children}</ListPreset>,
};
