/** The preset components as json-render renderers, shared by the chat/Panel and Feed registries. */
import React, {type ReactNode} from 'react';
import type {FlightData, FlightListData, FoodOrderData, HotelListData, ListData, OrderItemData, PlaceListData, PollData, PriceWatchData, ProductListData, RecommendationData, RideData, SmartHomeData, TrainListData, WeatherData, ParcelData, RecurringPlanData, BillSplitData, VideoTranslationData, MeetingNotesData, BriefingData, TaskFollowupData, MusicData, ChecklistData, VehicleStatusData, MediaDigestData, PhotoStyleData, CameraGuideData, MessageDigestData} from '../../model/presets';
import {FlightListPreset, PlaceListPreset, ProductListPreset, RidePreset, TrainListPreset} from './ChoicePresets';
import {FoodOrderPreset, PollPreset, PriceWatchPreset, RecommendationPreset} from './DecisionPresets';
import {BillSplitPreset, BriefingPreset, ChecklistPreset, MeetingNotesPreset, ParcelPreset, RecurringPlanPreset, TaskFollowupPreset} from './InfoPresets';
import {CameraGuidePreset, MediaDigestPreset, MessageDigestPreset, MusicPreset, PhotoStylePreset, VehicleStatusPreset, VideoTranslationPreset} from './MediaPresets';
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
  RidePreset: ({props, children, bindings}: Choosable<RideData>) =>
    <RidePreset text={props.text} data={props.data} selection={props.selection} binding={bindings?.selection}>{children}</RidePreset>,
  FlightListPreset: ({props, children, bindings}: Choosable<FlightListData>) =>
    <FlightListPreset text={props.text} data={props.data} selection={props.selection} binding={bindings?.selection}>{children}</FlightListPreset>,
  TrainListPreset: ({props, children, bindings}: Choosable<TrainListData>) =>
    <TrainListPreset text={props.text} data={props.data} selection={props.selection} binding={bindings?.selection}>{children}</TrainListPreset>,
  ProductListPreset: ({props, children, bindings}: Choosable<ProductListData>) =>
    <ProductListPreset text={props.text} data={props.data} selection={props.selection} binding={bindings?.selection}>{children}</ProductListPreset>,
  PlaceListPreset: ({props, children, bindings}: Choosable<PlaceListData>) =>
    <PlaceListPreset text={props.text} data={props.data} selection={props.selection} binding={bindings?.selection}>{children}</PlaceListPreset>,
  FoodOrderPreset: ({props, children, bindings}: Choosable<FoodOrderData>) =>
    <FoodOrderPreset text={props.text} data={props.data} selection={props.selection} binding={bindings?.selection}>{children}</FoodOrderPreset>,
  PriceWatchPreset: ({props, children}: Plain<PriceWatchData>) => <PriceWatchPreset text={props.text} data={props.data}>{children}</PriceWatchPreset>,
  RecommendationPreset: ({props, children}: Plain<RecommendationData>) => <RecommendationPreset text={props.text} data={props.data}>{children}</RecommendationPreset>,
  PollPreset: ({props, children, bindings}: Choosable<PollData>) =>
    <PollPreset text={props.text} data={props.data} selection={props.selection} binding={bindings?.selection}>{children}</PollPreset>,
  ParcelPreset: ({props, children}: Plain<ParcelData>) => <ParcelPreset text={props.text} data={props.data}>{children}</ParcelPreset>,
  RecurringPlanPreset: ({props, children}: Plain<RecurringPlanData>) => <RecurringPlanPreset text={props.text} data={props.data}>{children}</RecurringPlanPreset>,
  BillSplitPreset: ({props, children}: Plain<BillSplitData>) => <BillSplitPreset text={props.text} data={props.data}>{children}</BillSplitPreset>,
  VideoTranslationPreset: ({props, children}: Plain<VideoTranslationData>) => <VideoTranslationPreset text={props.text} data={props.data}>{children}</VideoTranslationPreset>,
  MeetingNotesPreset: ({props, children}: Plain<MeetingNotesData>) => <MeetingNotesPreset text={props.text} data={props.data}>{children}</MeetingNotesPreset>,
  BriefingPreset: ({props, children}: Plain<BriefingData>) => <BriefingPreset text={props.text} data={props.data}>{children}</BriefingPreset>,
  TaskFollowupPreset: ({props, children}: Plain<TaskFollowupData>) => <TaskFollowupPreset text={props.text} data={props.data}>{children}</TaskFollowupPreset>,
  MusicPreset: ({props, children}: Plain<MusicData>) => <MusicPreset text={props.text} data={props.data}>{children}</MusicPreset>,
  ChecklistPreset: ({props, children}: Plain<ChecklistData>) => <ChecklistPreset text={props.text} data={props.data}>{children}</ChecklistPreset>,
  VehicleStatusPreset: ({props, children}: Plain<VehicleStatusData>) => <VehicleStatusPreset text={props.text} data={props.data}>{children}</VehicleStatusPreset>,
  MediaDigestPreset: ({props, children}: Plain<MediaDigestData>) => <MediaDigestPreset text={props.text} data={props.data}>{children}</MediaDigestPreset>,
  PhotoStylePreset: ({props, children, bindings}: Choosable<PhotoStyleData>) =>
    <PhotoStylePreset text={props.text} data={props.data} selection={props.selection} binding={bindings?.selection}>{children}</PhotoStylePreset>,
  CameraGuidePreset: ({props, children, bindings}: Choosable<CameraGuideData>) =>
    <CameraGuidePreset text={props.text} data={props.data} selection={props.selection} binding={bindings?.selection}>{children}</CameraGuidePreset>,
  MessageDigestPreset: ({props, children, bindings}: Choosable<MessageDigestData>) =>
    <MessageDigestPreset text={props.text} data={props.data} selection={props.selection} binding={bindings?.selection}>{children}</MessageDigestPreset>,
  ListPreset: ({props, children, bindings}: Choosable<ListData>) =>
    <ListPreset text={props.text} data={props.data} selection={props.selection} binding={bindings?.selection}>{children}</ListPreset>,
};
