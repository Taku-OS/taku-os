/**
 * Presets that offer results to choose from (after Poki's ResultCardList): flights, trains,
 * products, places and ride classes. One frame draws the source header, the rows and the actions;
 * each preset draws its own row. The selected row is what the buttons send.
 */
import React, {type ReactNode} from 'react';
import {Pressable, StyleSheet, View} from 'react-native';
import {useBoundProp} from '@json-render/react-native';
import {radii} from '../../feed/feedTokens';
import {usePalette} from '../../feed/cardTheme';
import {FeedHeader, FeedIcon} from '../../feed/feedVisual';
import {defaultChoice, type FlightListData, type PlaceListData, type PresetName, type ProductListData, type RideData, type TrainListData} from '../../model/presets';
import {ActionRow, Chip, Label, PresetFrame, PresetImage, PresetShell, mediaSource} from './parts';

type Choosable = {text?: string; selection?: string[] | null; binding?: string; children?: ReactNode};

/** A row's selection mark: a filled ring when chosen. */
function Mark({on}: {on: boolean}) {
  const colors = usePalette();
  return <View style={[styles.mark, {borderColor: on ? colors.ink : colors.outline}]}>{on ? <View style={[styles.markDot, {backgroundColor: colors.ink}]}/> : null}</View>;
}

export function ChoiceCard<T extends {id: string; label: string}>({preset, data, items, header, before, after, row, text, selection, binding, children}: Choosable & {
  preset: PresetName; data: unknown; items: T[]; header?: ReactNode; before?: ReactNode; after?: ReactNode; row: (item: T, selected: boolean) => ReactNode;
}) {
  const [bound, setBound] = useBoundProp<string[] | null | undefined>(selection, binding);
  const colors = usePalette();
  const choosable = !!binding && items.length > 1 && React.Children.count(children) > 0;
  const selected = bound?.[0] ?? defaultChoice(preset, data);
  return <PresetShell text={text}><PresetFrame>
    {header}
    {before}
    <View style={styles.rows}>
      {items.map(item => {
        const on = choosable && item.id === selected;
        const body = <>{row(item, on)}{choosable ? <Mark on={on}/> : null}</>;
        return choosable
          ? <Pressable key={item.id} accessibilityRole="radio" accessibilityState={{selected: on}} accessibilityLabel={item.label} onPress={() => setBound([item.id])}
            style={({pressed}) => [styles.row, on && {backgroundColor: colors.inset}, pressed && styles.pressed]}>{body}</Pressable>
          : <View key={item.id} style={styles.row}>{body}</View>;
      })}
    </View>
    {after}
    <ActionRow>{children}</ActionRow>
  </PresetFrame></PresetShell>;
}

function Price({value, note}: {value?: string; note?: string}) {
  if (!value && !note) return null;
  return <View style={styles.price}>
    {value ? <Label text={value} variant="body-lg-medium" lines={1}/> : null}
    {note ? <Label text={note} variant="body-sm" tone="tertiary" lines={1}/> : null}
  </View>;
}

const join = (...parts: (string | undefined)[]) => parts.filter(Boolean).join(' · ');

export function FlightListPreset({data, ...rest}: Choosable & {data: FlightListData}) {
  return <ChoiceCard {...rest} preset="flight_list" data={data} items={data.items.map(item => ({...item, label: item.flightNo}))}
    header={<FeedHeader icon={mediaSource(data.sourceIcon)} title={data.source ?? data.route} trailing={data.source ? join(data.route, data.date) : data.date}/>}
    row={flight => <>
      <PresetImage src={flight.airlineIcon} label={flight.airline} width={32} height={32} radius={16} fallback={flight.airline}/>
      <View style={styles.body}>
        <View style={styles.times}>
          <Label text={flight.depart} variant="heading-lg" lines={1}/>
          <Label text="→" tone="tertiary"/>
          <Label text={flight.arrive} variant="heading-lg" lines={1}/>
          {flight.arriveDay ? <Label text={flight.arriveDay} variant="body-sm" tone="tertiary"/> : null}
        </View>
        <Label text={join(`${flight.from}–${flight.to}`, flight.duration, flight.stops)} variant="body-sm" tone="secondary" lines={1}/>
        <Label text={join(flight.airline, flight.flightNo, flight.note)} variant="body-sm" tone="tertiary" lines={1}/>
      </View>
      <Price value={flight.price}/>
    </>}/>;
}

export function TrainListPreset({data, ...rest}: Choosable & {data: TrainListData}) {
  const route = data.from && data.to ? `${data.from} → ${data.to}` : undefined;
  return <ChoiceCard {...rest} preset="train_list" data={data} items={data.items.map(item => ({...item, label: item.number}))}
    header={<FeedHeader title={data.source ?? route} trailing={data.source ? join(route, data.date) : data.date}/>}
    row={train => <>
      <View style={styles.body}>
        <View style={styles.times}>
          <Label text={train.depart} variant="heading-lg" lines={1}/>
          <Label text="→" tone="tertiary"/>
          <Label text={train.arrive} variant="heading-lg" lines={1}/>
          {train.arriveDay ? <Label text={train.arriveDay} variant="body-sm" tone="tertiary"/> : null}
        </View>
        <Label text={`${train.from} → ${train.to}`} variant="body-sm" tone="secondary" lines={1}/>
        <Label text={join(train.number, train.duration)} variant="body-sm" tone="tertiary" lines={1}/>
        {train.legs?.map((leg, i) => <Label key={i} text={`${leg.number} ${leg.from} ${leg.depart} → ${leg.to} ${leg.arrive}`} variant="body-sm" tone="tertiary" lines={1}/>)}
        {train.note ? <Label text={train.note} variant="body-sm" tone="tertiary" lines={2}/> : null}
      </View>
      <Price value={train.price} note={join(train.seat, train.availability)}/>
    </>}/>;
}

export function ProductListPreset({data, ...rest}: Choosable & {data: ProductListData}) {
  return <ChoiceCard {...rest} preset="product_list" data={data} items={data.items.map(item => ({...item, label: item.title}))}
    header={data.source || data.query ? <FeedHeader icon={mediaSource(data.sourceIcon)} title={data.source ?? data.query} trailing={data.source ? data.query : undefined}/> : null}
    row={product => <>
      <PresetImage src={product.image} label={product.title} width={64} height={64} radius={radii.lg} fallback={product.title}/>
      <View style={styles.body}>
        <Label text={product.title} variant="body-md-medium" lines={2}/>
        {product.shop || product.sold ? <Label text={join(product.shop, product.sold)} variant="body-sm" tone="secondary" lines={1}/> : null}
        {product.delivery || product.note ? <Label text={join(product.delivery, product.note)} variant="body-sm" tone="tertiary" lines={1}/> : null}
      </View>
      <Price value={product.price} note={product.priceNote}/>
    </>}/>;
}

export function PlaceListPreset({data, ...rest}: Choosable & {data: PlaceListData}) {
  return <ChoiceCard {...rest} preset="place_list" data={data} items={data.items.map(item => ({...item, label: item.title}))}
    header={data.source || data.query ? <FeedHeader icon={mediaSource(data.sourceIcon)} title={data.source ?? data.query} trailing={data.source ? data.query : undefined}/> : null}
    row={place => <>
      <PresetImage src={place.image} label={place.title} width={64} height={64} radius={radii.lg} fallback={place.title}/>
      <View style={styles.body}>
        <Label text={place.title} variant="body-md-medium" lines={1}/>
        {place.rating || place.reviews || place.price ? <View style={styles.inline}>
          {place.rating ? <><FeedIcon name="star" pixels={12}/><Label text={place.rating} variant="body-sm-medium" tone="secondary"/></> : null}
          {place.reviews || place.price ? <Label text={join(place.reviews, place.price)} variant="body-sm" tone="secondary" lines={1}/> : null}
        </View> : null}
        {place.category || place.area || place.distance ? <Label text={join(place.category, place.area, place.distance)} variant="body-sm" tone="tertiary" lines={1}/> : null}
        {place.note ? <Label text={place.note} variant="body-sm" tone="tertiary" lines={2}/> : null}
      </View>
    </>}/>;
}

/** The pickup and drop-off pair on a rail, as the ride reference draws them. */
function Stops({origin, destination}: {origin: RideData['origin']; destination: RideData['destination']}) {
  const colors = usePalette();
  const stop = (point: RideData['origin'], color: string) => <View style={styles.stop}>
    <View style={[styles.stopDot, {backgroundColor: color}]}/>
    <View style={styles.body}>
      <Label text={point.label} variant="body-md-medium" lines={1}/>
      {point.address ? <Label text={point.address} variant="body-sm" tone="tertiary" lines={1}/> : null}
    </View>
  </View>;
  return <View style={[styles.stops, {backgroundColor: colors.subtle}]}>
    {stop(origin, '#3B82F6')}
    <View style={[styles.stopRail, {backgroundColor: colors.strong}]}/>
    {stop(destination, '#EF4444')}
  </View>;
}

export function RidePreset({data, ...rest}: Choosable & {data: RideData}) {
  const map = mediaSource(data.map);
  return <ChoiceCard {...rest} preset="ride" data={data} items={data.vehicles.map(vehicle => ({...vehicle, label: vehicle.name}))}
    header={<FeedHeader icon={mediaSource(data.providerIcon)} title={data.provider} trailing={data.status}/>}
    before={<>{map ? <PresetImage src={data.map} label={`${data.origin.label} → ${data.destination.label}`} aspectRatio={16 / 9}/> : null}
      <Stops origin={data.origin} destination={data.destination}/></>}
    row={vehicle => <>
      <PresetImage src={vehicle.image} label={vehicle.name} width={48} height={48} radius={radii.lg} fit="contain" fallback={vehicle.name}/>
      <View style={styles.body}>
        <View style={styles.inline}>
          <Label text={vehicle.name} variant="body-lg-medium" lines={1}/>
          {vehicle.badge ? <Chip text={vehicle.badge}/> : null}
        </View>
        {vehicle.eta || vehicle.seats || vehicle.note ? <Label text={join(vehicle.eta, vehicle.seats, vehicle.note)} variant="body-sm" tone="tertiary" lines={1}/> : null}
      </View>
      <Price value={vehicle.price}/>
    </>}/>;
}

const styles = StyleSheet.create({
  rows: {gap: 4},
  row: {flexDirection: 'row', alignItems: 'center', gap: 12, padding: 8, borderRadius: radii.xl},
  pressed: {opacity: 0.6},
  body: {flex: 1, minWidth: 0, gap: 2},
  price: {alignItems: 'flex-end', flexShrink: 0, maxWidth: '38%'},
  mark: {width: 18, height: 18, borderRadius: 9, borderWidth: 1.5, alignItems: 'center', justifyContent: 'center'},
  markDot: {width: 8, height: 8, borderRadius: 4},
  times: {flexDirection: 'row', alignItems: 'baseline', gap: 6},
  inline: {flexDirection: 'row', alignItems: 'center', gap: 4},
  stops: {borderRadius: radii.xl, padding: 12, gap: 0},
  stop: {flexDirection: 'row', alignItems: 'center', gap: 12},
  stopDot: {width: 10, height: 10, borderRadius: 5},
  stopRail: {width: 1, height: 12, marginLeft: 4.5},
});
